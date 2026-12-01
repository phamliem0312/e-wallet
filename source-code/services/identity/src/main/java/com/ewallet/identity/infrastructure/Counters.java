package com.ewallet.identity.infrastructure;

import com.ewallet.identity.config.AuthProperties;
import com.ewallet.identity.domain.OtpCodes;
import com.ewallet.platform.core.error.CommonErrorCode;
import com.ewallet.platform.core.error.PlatformException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Bộ đếm trên Redis: giới hạn tần suất (FR-43), khoá gửi lại và trần gửi OTP (FR-12, FR-13), challenge giả.
 * Đặt ở Redis chứ không ở DB để SĐT có và không có tài khoản bị giới hạn giống hệt nhau (FR-02, FR-32).
 * Redis khởi động lại thì mất bộ đếm (OQ-046). Khoá Redis chỉ chứa giá trị băm, không chứa SĐT.
 */
@Component
public class Counters {

    private final StringRedisTemplate redis;
    private final AuthProperties props;

    public Counters(StringRedisTemplate redis, AuthProperties props) {
        this.redis = redis;
        this.props = props;
    }

    /**
     * Giới hạn tần suất theo cấu hình {@code auth.ratelimit.<name>}; không cấu hình thì không giới hạn.
     * ponytail: cửa sổ cố định (cho phép tối đa 2 lần ngưỡng quanh ranh giới cửa sổ); cần chặt hơn thì đổi sang
     * cửa sổ trượt.
     */
    public void checkRate(String name, String subject) {
        AuthProperties.RateLimit limit = props.ratelimit() == null ? null : props.ratelimit().get(name);
        if (limit == null) return;
        String key = "rl:" + name + ":" + digest(subject);
        long count = increment(key, limit.window().toSeconds());
        if (count > limit.limit()) throw rateLimited(ttlSeconds(key));
    }

    /** FR-13 rồi FR-12: chặn nếu vượt trần gửi hoặc chưa tới lúc được gửi lại; nếu được thì đặt khoá gửi lại. */
    public void acquireSend(String purpose, String phone, byte[] payloadHash, Instant now) {
        String sends = redis.opsForValue().get(sendsKey(purpose, phone));
        if (sends != null && Long.parseLong(sends) >= props.otp().maxSends()) {
            throw rateLimited(ttlSeconds(sendsKey(purpose, phone)));
        }
        String key = resendKey(purpose, phone, payloadHash);
        String until = redis.opsForValue().get(key);
        if (until != null && Long.parseLong(until) > now.toEpochMilli()) {
            throw rateLimited((Long.parseLong(until) - now.toEpochMilli() + 999) / 1000);
        }
        // Giá trị là thời điểm được gửi lại (so bằng đồng hồ của ứng dụng); TTL chỉ để Redis tự dọn.
        redis.opsForValue().set(key, String.valueOf(now.plus(props.otp().resendAfter()).toEpochMilli()),
                props.otp().resendAfter());
    }

    /** Gửi thất bại: không tính vào trần và không khoá gửi lại (FR-14). */
    public void releaseSend(String purpose, String phone, byte[] payloadHash) {
        redis.delete(resendKey(purpose, phone, payloadHash));
    }

    public void recordSend(String purpose, String phone) {
        increment(sendsKey(purpose, phone), props.otp().sendWindow().toSeconds());
    }

    public Instant resendAfter(Instant now) {
        return now.plus(props.otp().resendAfter());
    }

    // ---- Challenge giả (BR-11; data model mục "Challenge giả (Redis)") ----

    /**
     * Ghi challenge giả và đặt nó làm challenge giả còn sống của (mục đích, SĐT). {@code expiresAt} nằm trong hash để
     * hạn được so bằng đồng hồ của ứng dụng như challenge thật; TTL chỉ để Redis tự dọn.
     */
    public void registerDecoy(UUID challengeId, String purpose, String phone, Instant expiresAt) {
        String key = "decoy:" + challengeId;
        redis.opsForHash().putAll(key, Map.of("purpose", purpose, "phone", digest(phone), "attempts", "0",
                "expiresAt", String.valueOf(expiresAt.toEpochMilli())));
        redis.expire(key, props.otp().ttl());
        redis.opsForValue().set(activeDecoyKey(purpose, phone), challengeId.toString(), props.otp().ttl());
    }

    /** Cấp challenge mới (thật hoặc giả) cho (mục đích, SĐT): vô hiệu challenge giả còn sống (BR-11 d). */
    public void dropDecoy(String purpose, String phone) {
        String old = redis.opsForValue().getAndDelete(activeDecoyKey(purpose, phone));
        if (old != null) redis.delete("decoy:" + old);
    }

    /**
     * Một lần nhập mã vào challenge giả, nguyên tử. Sai mục đích, không tồn tại hoặc hết hạn: không tăng lượt.
     * @return số lần đã nhập sau lần này; rỗng nếu không có challenge giả còn hạn của mục đích này
     */
    public OptionalInt decoyAttempt(UUID challengeId, String purpose, Instant now) {
        Long attempts = redis.execute(DECOY_ATTEMPT, List.of("decoy:" + challengeId), purpose,
                String.valueOf(now.toEpochMilli()));
        return attempts == null || attempts < 0 ? OptionalInt.empty() : OptionalInt.of(attempts.intValue());
    }

    /** Challenge giả còn dùng được của mục đích này có được cấp cho {@code phone} không (BR-11 c: chính sách mật khẩu). */
    public boolean isLiveDecoyFor(UUID challengeId, String purpose, String phone, Instant now) {
        List<Object> v = redis.opsForHash().multiGet("decoy:" + challengeId,
                List.of("purpose", "phone", "attempts", "expiresAt"));
        return purpose.equals(v.get(0)) && digest(phone).equals(v.get(1)) && v.get(2) != null && v.get(3) != null
                && Long.parseLong((String) v.get(2)) < props.otp().maxAttempts()
                && now.toEpochMilli() < Long.parseLong((String) v.get(3));
    }

    private static final RedisScript<Long> DECOY_ATTEMPT = RedisScript.of("""
            local v = redis.call('HMGET', KEYS[1], 'purpose', 'expiresAt')
            if v[1] ~= ARGV[1] or not v[2] or tonumber(ARGV[2]) >= tonumber(v[2]) then return -1 end
            return redis.call('HINCRBY', KEYS[1], 'attempts', 1)
            """, Long.class);

    private static String activeDecoyKey(String purpose, String phone) {
        return "decoy:active:" + purpose + ":" + digest(phone);
    }

    private long increment(String key, long windowSeconds) {
        Long count = redis.opsForValue().increment(key);
        Long ttl = redis.getExpire(key, TimeUnit.SECONDS);
        // Đặt hạn khi tạo khoá; cũng sửa trường hợp khoá bị mất hạn (tiến trình chết giữa INCR và EXPIRE).
        if (ttl == null || ttl < 0) redis.expire(key, windowSeconds, TimeUnit.SECONDS);
        return count == null ? 0 : count;
    }

    private long ttlSeconds(String key) {
        Long ttl = redis.getExpire(key, TimeUnit.SECONDS);
        return ttl == null || ttl < 1 ? 1 : ttl;
    }

    private static PlatformException rateLimited(long retryAfterSeconds) {
        return new PlatformException(CommonErrorCode.RATE_LIMITED,
                Map.of("retryAfterSeconds", Math.max(1, retryAfterSeconds)));
    }

    private static String sendsKey(String purpose, String phone) {
        return "otp:sends:" + purpose + ":" + digest(phone);
    }

    private static String resendKey(String purpose, String phone, byte[] payloadHash) {
        return "otp:resend:" + purpose + ":" + digest(phone)
                + (payloadHash == null ? "" : ":" + HexFormat.of().formatHex(payloadHash, 0, 8));
    }

    private static String digest(String value) {
        return HexFormat.of().formatHex(OtpCodes.sha256(value), 0, 16);
    }
}
