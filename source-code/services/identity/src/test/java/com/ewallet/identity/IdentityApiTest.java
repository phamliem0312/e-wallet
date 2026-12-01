package com.ewallet.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.ewallet.identity.domain.OtpCodes;
import com.ewallet.identity.infrastructure.CustomerStore;
import com.ewallet.identity.infrastructure.InMemoryMessageSender;
import com.ewallet.identity.infrastructure.InMemoryMessageSender.Message;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Test hợp đồng HTTP của identity trên Postgres, Kafka và Redis thật. ID theo
 * docs/test-cases/F-ACC-01-dang-ky-dang-nhap.md. Mỗi test dùng SĐT và IP riêng; đồng hồ điều khiển được.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "ewallet.outbox.poll-interval=PT0.1S",
        "spring.kafka.consumer.auto-offset-reset=earliest",
        "logging.level.com.ewallet=DEBUG", // TC-ACC-092 quét log ở mức DEBUG
})
@Testcontainers
@AutoConfigureObservability(tracing = false) // SpringBootTest tắt registry Prometheus mặc định; TC-ACC-052 cần đọc metric
class IdentityApiTest {

    static final String PASSWORD = "matkhau-dai-va-kho-doan";
    static final String TERMS = "2026-11";

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.8.0"));
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", PG::getJdbcUrl);
        registry.add("spring.datasource.username", PG::getUsername);
        registry.add("spring.datasource.password", PG::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    static class MutableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-11-10T08:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    @TestConfiguration
    static class TestClock {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock();
        }
    }

    static final AtomicInteger SEQUENCE = new AtomicInteger();

    @Autowired TestRestTemplate rest;
    @Autowired InMemoryMessageSender sender;
    @Autowired JdbcClient jdbc;
    @Autowired MutableClock clock;
    @Autowired ObjectMapper json;
    @Autowired CustomerStore customers;

    String ip;

    @BeforeEach
    void isolate() {
        ip = "203.0.113." + (SEQUENCE.incrementAndGet() % 250 + 1); // IP riêng: không dính giới hạn tần suất của test khác
        sender.setFailing(false);
    }

    /** Đổi sang IP mới giữa test: giới hạn tần suất theo IP đếm theo thời gian thật, không theo đồng hồ test. */
    void freshIp() {
        int n = SEQUENCE.incrementAndGet();
        ip = "198.18." + (n / 250 % 250) + "." + (n % 250 + 1);
    }

    // ================= Đăng ký =================

    @Test
    @DisplayName("TC-ACC-020, 022, 025, 026: đăng ký tạo tài khoản, đồng ý, thiết bị, phiên và event; challenge không dùng lại được")
    void registrationCreatesEverythingOnce() throws Exception {
        String phone = newPhone();
        Instant start = clock.instant();

        ResponseEntity<JsonNode> started = post("/api/v1/auth/register", Map.of("phone", phone));
        assertThat(started.getStatusCode().value()).isEqualTo(201);
        JsonNode challenge = started.getBody();
        assertThat(challenge.get("factor").asText()).isEqualTo("OTP");
        assertThat(Instant.parse(challenge.get("expiresAt").asText())).isEqualTo(start.plus(Duration.ofMinutes(3)));
        assertThat(Instant.parse(challenge.get("resendAfter").asText())).isEqualTo(start.plusSeconds(30));
        assertThat(challenge.get("attemptsRemaining").asInt()).isEqualTo(5);
        assertThat(challenge.get("destinationMasked").asText()).isEqualTo("0900 *** " + phone.substring(7))
                .doesNotContain(phone.substring(4, 7) + phone.substring(7));
        assertThat(otpsTo(phone)).hasSize(1).first().asString().matches("[0-9]{6}");
        assertThat(count("select count(*) from identity.customer where phone = ?", e164(phone))).isZero();

        Map<String, Object> request = registration(challenge, otpsTo(phone).get(0), "dev-1");
        ResponseEntity<JsonNode> done = post("/api/v1/auth/register/verify", request);
        assertThat(done.getStatusCode().value()).isEqualTo(201);
        assertThat(fieldNames(done.getBody())).containsExactlyInAnyOrder("accessToken", "refreshToken",
                "accessTokenExpiresAt", "refreshTokenExpiresAt");

        UUID customerId = customerId(phone);
        assertThat(jdbc.sql("select status || ':' || kyc_tier || ':' || version || ':' || full_name "
                + "from identity.customer where id = ?").param(customerId).query(String.class).single())
                .isEqualTo("ACTIVE:0:1:Nguyễn Văn A");
        assertThat(jdbc.sql("select password_hash from identity.credential where customer_id = ?").param(customerId)
                .query(String.class).single()).startsWith("$argon2id$").doesNotContain(PASSWORD);
        assertThat(jdbc.sql("select purpose || ':' || terms_version || ':' || granted || ':' || host(ip) || ':' || user_agent "
                + "from identity.consent where customer_id = ?").param(customerId).query(String.class).single())
                .isEqualTo("TERMS:" + TERMS + ":true:" + ip + ":IdentityApiTest");
        assertThat(count("select count(*) from identity.device where customer_id = ? and trusted_at is not null "
                + "and octet_length(fingerprint_hash) = 32", customerId)).isEqualTo(1);

        // EV-01: đúng một CustomerRegistered trên Kafka, không có mật khẩu hay họ tên đầy đủ
        List<JsonNode> events = eventsFor("identity.events", customerId.toString(), 1);
        JsonNode event = events.get(0);
        assertThat(event.get("type").asText()).isEqualTo("CustomerRegistered");
        assertThat(event.get("source").asText()).isEqualTo("identity");
        assertThat(event.get("aggregateversion").asLong()).isEqualTo(1);
        assertThat(event.get("data").get("phone").asText()).isEqualTo(e164(phone));
        assertThat(event.get("data").get("displayMasked").asText()).isEqualTo("NGUYEN V*** A");
        assertThat(event.toString()).doesNotContain(PASSWORD).doesNotContain("Nguyễn Văn A");
        // EV-08: audit không chứa mật khẩu hay OTP
        String audit = jdbc.sql("select payload::text from outbox where topic = 'audit.records' and event_key = ?")
                .param(customerId.toString()).query(String.class).single();
        assertThat(audit).contains("CUSTOMER_REGISTERED").contains(ip).doesNotContain(PASSWORD)
                .doesNotContain(otpsTo(phone).get(0));

        // TC-025: challenge đã dùng
        ResponseEntity<JsonNode> again = post("/api/v1/auth/register/verify", request);
        assertProblem(again, 422, "CHALLENGE_INVALID");
        assertThat(count("select count(*) from identity.customer where phone = ?", e164(phone))).isEqualTo(1);

        // TC-026: thiết bị đăng ký là thiết bị đã biết
        assertThat(login(phone, PASSWORD, "dev-1").getStatusCode().value()).isEqualTo(200);
        assertThat(otpsTo(phone)).hasSize(1);
    }

    @Test
    @DisplayName("TC-ACC-021: SĐT đã đăng ký nhận phản hồi giống hệt, không có OTP, và challenge giả hành xử như thật")
    void registeredPhoneIsNotRevealed() {
        String fresh = newPhone();
        String taken = newPhone();
        register(taken, "dev-1");
        int otpsBefore = otpsTo(taken).size();
        // trong 30 giây đầu yêu cầu bị chặn gửi lại (429) y như SĐT chưa đăng ký; qua thời gian đó mới so phản hồi
        assertProblem(post("/api/v1/auth/register", Map.of("phone", taken)), 429, "RATE_LIMITED");
        clock.advance(Duration.ofSeconds(30));

        JsonNode real = post("/api/v1/auth/register", Map.of("phone", fresh)).getBody();
        ResponseEntity<JsonNode> decoy = post("/api/v1/auth/register", Map.of("phone", taken));

        assertThat(decoy.getStatusCode().value()).isEqualTo(201);
        assertThat(fieldNames(decoy.getBody())).isEqualTo(fieldNames(real));
        assertThat(otpsTo(taken)).hasSize(otpsBefore);
        assertThat(noticesTo(taken, "PHONE_ALREADY_REGISTERED")).hasSize(1);
        assertThat(noticesTo(taken, "PHONE_ALREADY_REGISTERED").get(0).code()).isNull();

        // Nhập mã bất kỳ: bị từ chối và đếm lượt y như challenge thật với mã sai
        ResponseEntity<JsonNode> guess = post("/api/v1/auth/register/verify", registration(decoy.getBody(), "000000", "dev-2"));
        assertProblem(guess, 422, "CHALLENGE_INVALID");
        assertThat(guess.getBody().get("params").get("attemptsRemaining").asInt()).isEqualTo(4);
        ResponseEntity<JsonNode> wrongOnReal = post("/api/v1/auth/register/verify", registration(real, wrongOtp(fresh), "dev-2"));
        assertThat(fieldNames(wrongOnReal.getBody())).isEqualTo(fieldNames(guess.getBody()));
        assertThat(count("select count(*) from identity.customer where phone = ?", e164(taken))).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-ACC-023, 024: thiếu đồng ý hoặc mật khẩu sai chính sách không tiêu hao lượt OTP")
    void formatAndConsentAreCheckedBeforeOtp() {
        String phone = newPhone();
        JsonNode challenge = post("/api/v1/auth/register", Map.of("phone", phone)).getBody();
        String otp = otpsTo(phone).get(0);

        Map<String, Object> noTerms = registration(challenge, otp, "dev-1");
        noTerms.remove("termsVersion");
        ResponseEntity<JsonNode> missing = post("/api/v1/auth/register/verify", noTerms);
        assertProblem(missing, 422, "CONSENT_REQUIRED");
        assertThat(missing.getBody().get("params").get("currentTermsVersion").asText()).isEqualTo(TERMS);

        Map<String, Object> oldTerms = registration(challenge, otp, "dev-1");
        oldTerms.put("termsVersion", "2026-01");
        assertProblem(post("/api/v1/auth/register/verify", oldTerms), 422, "CONSENT_REQUIRED");

        Map<String, Object> shortPassword = registration(challenge, otp, "dev-1");
        shortPassword.put("password", "1234567");
        ResponseEntity<JsonNode> policy = post("/api/v1/auth/register/verify", shortPassword);
        assertProblem(policy, 400, "VALIDATION_ERROR");
        assertThat(policy.getBody().get("errors").get(0).get("field").asText()).isEqualTo("password");

        Map<String, Object> phoneAsPassword = registration(challenge, otp, "dev-1");
        phoneAsPassword.put("password", phone);
        assertProblem(post("/api/v1/auth/register/verify", phoneAsPassword), 400, "VALIDATION_ERROR");

        Map<String, Object> unknownField = registration(challenge, otp, "dev-1");
        unknownField.put("isAdmin", true);
        assertProblem(post("/api/v1/auth/register/verify", unknownField), 400, "VALIDATION_ERROR");

        assertThat(count("select attempts from identity.otp_challenge where id = ?",
                UUID.fromString(challenge.get("challengeId").asText()))).isZero();
        assertThat(count("select count(*) from identity.customer where phone = ?", e164(phone))).isZero();
        // cùng OTP vẫn dùng được
        assertThat(post("/api/v1/auth/register/verify", registration(challenge, otp, "dev-1")).getStatusCode().value())
                .isEqualTo(201);
    }

    @Test
    @DisplayName("TC-ACC-010: hai yêu cầu hoàn tất đồng thời với cùng challenge chỉ tạo một tài khoản")
    void concurrentCompletionCreatesOneAccount() throws Exception {
        String phone = newPhone();
        JsonNode challenge = post("/api/v1/auth/register", Map.of("phone", phone)).getBody();
        Map<String, Object> request = registration(challenge, otpsTo(phone).get(0), "dev-1");

        List<Integer> statuses = inParallel(() -> post("/api/v1/auth/register/verify", request).getStatusCode().value(),
                () -> post("/api/v1/auth/register/verify", request).getStatusCode().value());

        assertThat(statuses).containsOnlyOnce(201);
        assertThat(statuses).allMatch(status -> status == 201 || status == 409 || status == 422);
        assertThat(count("select count(*) from identity.customer where phone = ?", e164(phone))).isEqualTo(1);
        assertThat(count("select count(*) from outbox where event_type = 'CustomerRegistered' and event_key = ?",
                customerId(phone).toString())).isEqualTo(1);
    }

    // ================= OTP và challenge =================

    @Test
    @DisplayName("TC-ACC-030: OTP hết hạn đúng tại thời điểm hết hạn")
    void otpExpiresExactlyAtExpiry() {
        String early = newPhone();
        JsonNode first = post("/api/v1/auth/register", Map.of("phone", early)).getBody();
        clock.advance(Duration.ofSeconds(179));
        assertThat(post("/api/v1/auth/register/verify", registration(first, otpsTo(early).get(0), "dev-1"))
                .getStatusCode().value()).isEqualTo(201);

        String late = newPhone();
        JsonNode second = post("/api/v1/auth/register", Map.of("phone", late)).getBody();
        clock.advance(Duration.ofSeconds(180));
        assertProblem(post("/api/v1/auth/register/verify", registration(second, otpsTo(late).get(0), "dev-1")),
                422, "CHALLENGE_INVALID");
        assertThat(count("select count(*) from identity.customer where phone = ?", e164(late))).isZero();
    }

    @Test
    @DisplayName("TC-ACC-032: challenge không dùng được cho mục đích hoặc đối tượng khác")
    void challengeIsBoundToItsPurpose() {
        String phone = newPhone();
        JsonNode registerChallenge = post("/api/v1/auth/register", Map.of("phone", phone)).getBody();
        String otp = otpsTo(phone).get(0);
        String id = registerChallenge.get("challengeId").asText();

        assertProblem(post("/api/v1/auth/login/verify",
                Map.of("challengeId", id, "otp", otp, "deviceFingerprint", "dev-1")), 422, "CHALLENGE_INVALID");
        assertProblem(post("/api/v1/auth/password/reset",
                Map.of("challengeId", id, "otp", otp, "newPassword", PASSWORD)), 422, "CHALLENGE_INVALID");
        // dùng sai chỗ không làm hỏng challenge
        assertThat(post("/api/v1/auth/register/verify", registration(registerChallenge, otp, "dev-1"))
                .getStatusCode().value()).isEqualTo(201);

        JsonNode resetChallenge = post("/api/v1/auth/password/forgot", Map.of("phone", phone)).getBody();
        assertProblem(post("/api/v1/auth/login/verify", Map.of("challengeId", resetChallenge.get("challengeId").asText(),
                "otp", otpsTo(phone).get(0), "deviceFingerprint", "dev-1")), 422, "CHALLENGE_INVALID");

        // (c) LOGIN_NEW_DEVICE của khách A dùng ở hoàn tất đăng ký
        clock.advance(Duration.ofSeconds(31));
        ResponseEntity<JsonNode> challenged = login(phone, PASSWORD, "dev-2");
        assertProblem(challenged, 422, "CHALLENGE_REQUIRED");
        Map<String, Object> asRegistration = registration(challenged.getBody().get("params"), otpsTo(phone).get(0), "dev-2");
        assertProblem(post("/api/v1/auth/register/verify", asRegistration), 422, "CHALLENGE_INVALID");
    }

    @Test
    @DisplayName("TC-ACC-033: nhập sai 5 lần thì mã đúng cũng bị từ chối")
    void attemptsAreExhaustedAfterFiveWrongCodes() {
        String phone = newPhone();
        JsonNode challenge = post("/api/v1/auth/register", Map.of("phone", phone)).getBody();
        String wrong = wrongOtp(phone);

        for (int remaining = 4; remaining >= 0; remaining--) {
            ResponseEntity<JsonNode> response = post("/api/v1/auth/register/verify", registration(challenge, wrong, "dev-1"));
            assertProblem(response, 422, "CHALLENGE_INVALID");
            assertThat(response.getBody().get("params").get("attemptsRemaining").asInt()).isEqualTo(remaining);
        }
        ResponseEntity<JsonNode> correct = post("/api/v1/auth/register/verify",
                registration(challenge, otpsTo(phone).get(0), "dev-1"));
        assertProblem(correct, 422, "CHALLENGE_INVALID");
        assertThat(count("select count(*) from identity.customer where phone = ?", e164(phone))).isZero();
    }

    @Test
    @DisplayName("TC-ACC-034: gửi lại OTP bị chặn trước 30 giây, sau đó challenge mới thay challenge cũ")
    void resendIsThrottledThenSupersedesOldChallenge() {
        String phone = newPhone();
        JsonNode first = post("/api/v1/auth/register", Map.of("phone", phone)).getBody();
        String firstOtp = otpsTo(phone).get(0);

        clock.advance(Duration.ofSeconds(29));
        ResponseEntity<JsonNode> tooSoon = post("/api/v1/auth/register", Map.of("phone", phone));
        assertProblem(tooSoon, 429, "RATE_LIMITED");
        assertThat(tooSoon.getHeaders().getFirst("Retry-After")).isEqualTo("1");
        assertThat(otpsTo(phone)).hasSize(1);

        clock.advance(Duration.ofSeconds(1));
        ResponseEntity<JsonNode> second = post("/api/v1/auth/register", Map.of("phone", phone));
        assertThat(second.getStatusCode().value()).isEqualTo(201);
        assertThat(second.getBody().get("challengeId")).isNotEqualTo(first.get("challengeId"));
        String secondOtp = otpsTo(phone).get(0);

        assertProblem(post("/api/v1/auth/register/verify", registration(first, firstOtp, "dev-1")), 422, "CHALLENGE_INVALID");
        assertThat(post("/api/v1/auth/register/verify", registration(second.getBody(), secondOtp, "dev-1"))
                .getStatusCode().value()).isEqualTo(201);
    }

    @Test
    @DisplayName("TC-ACC-035: lần gửi OTP thứ 6 trong một giờ bị chặn")
    void sendsAreCappedPerPhone() {
        String phone = newPhone();
        for (int i = 1; i <= 5; i++) {
            assertThat(post("/api/v1/auth/register", Map.of("phone", phone)).getStatusCode().value()).isEqualTo(201);
            clock.advance(Duration.ofSeconds(30));
        }
        assertProblem(post("/api/v1/auth/register", Map.of("phone", phone)), 429, "RATE_LIMITED");
        assertThat(otpsTo(phone)).hasSize(5);

        // SĐT đã đăng ký bị chặn y như vậy: lần gửi đăng ký là lần 1, thêm 4 lần nữa, lần thứ 6 bị chặn
        String taken = newPhone();
        register(taken, "dev-1");
        for (int i = 2; i <= 5; i++) {
            clock.advance(Duration.ofSeconds(30));
            assertThat(post("/api/v1/auth/register", Map.of("phone", taken)).getStatusCode().value()).as("lần %d", i)
                    .isEqualTo(201);
        }
        clock.advance(Duration.ofSeconds(30));
        assertProblem(post("/api/v1/auth/register", Map.of("phone", taken)), 429, "RATE_LIMITED");
    }

    @Test
    @DisplayName("TC-ACC-036: không giao được OTP thì OTP_SEND_FAILED, không tính vào trần và không khoá gửi lại")
    void failedHandoverIsReportedAndNotCounted() {
        String phone = newPhone();
        sender.setFailing(true);
        ResponseEntity<JsonNode> failed = post("/api/v1/auth/register", Map.of("phone", phone));
        assertProblem(failed, 503, "OTP_SEND_FAILED");
        assertThat(count("select count(*) from identity.otp_challenge where phone = ? and superseded_at is null",
                e164(phone))).isZero();

        sender.setFailing(false);
        assertThat(post("/api/v1/auth/register", Map.of("phone", phone)).getStatusCode().value()).isEqualTo(201);
        assertThat(otpsTo(phone)).hasSize(1);
    }

    @Test
    @DisplayName("TC-ACC-037: challenge giả từ chối mật khẩu bằng SĐT y như challenge thật, không tiêu hao lượt")
    void decoyAppliesPasswordPolicyLikeReal() {
        String taken = newPhone();   // X: đã có tài khoản → đăng ký nhận challenge giả; quên mật khẩu nhận challenge thật
        String fresh = newPhone();   // Y: chưa có tài khoản → đăng ký nhận challenge thật
        String unknown = newPhone(); // Z: không có tài khoản → quên mật khẩu nhận challenge giả
        register(taken, "dev-1");
        clock.advance(Duration.ofSeconds(30));
        JsonNode decoy = post("/api/v1/auth/register", Map.of("phone", taken)).getBody();
        JsonNode real = post("/api/v1/auth/register", Map.of("phone", fresh)).getBody();
        JsonNode resetDecoy = post("/api/v1/auth/password/forgot", Map.of("phone", unknown)).getBody();
        JsonNode resetReal = post("/api/v1/auth/password/forgot", Map.of("phone", taken)).getBody();

        for (boolean e164Form : List.of(false, true)) { // (a) dạng 0..., (b) dạng +84...
            Map<String, Object> onDecoy = registration(decoy, "000000", "dev-2");
            onDecoy.put("password", e164Form ? e164(taken) : taken);
            Map<String, Object> onReal = registration(real, wrongOtp(fresh), "dev-2");
            onReal.put("password", e164Form ? e164(fresh) : fresh);
            ResponseEntity<JsonNode> fromDecoy = post("/api/v1/auth/register/verify", onDecoy);
            ResponseEntity<JsonNode> fromReal = post("/api/v1/auth/register/verify", onReal);
            assertProblem(fromDecoy, 400, "VALIDATION_ERROR");
            assertThat(fromDecoy.getBody().get("errors").get(0).get("field").asText()).isEqualTo("password");
            assertThat(withoutTraceId(fromDecoy.getBody())).isEqualTo(withoutTraceId(fromReal.getBody()));
        }
        // (c) quên mật khẩu
        ResponseEntity<JsonNode> fromDecoy = post("/api/v1/auth/password/reset", Map.of("challengeId",
                resetDecoy.get("challengeId").asText(), "otp", "000000", "newPassword", unknown));
        ResponseEntity<JsonNode> fromReal = post("/api/v1/auth/password/reset", Map.of("challengeId",
                resetReal.get("challengeId").asText(), "otp", wrongOtp(taken), "newPassword", taken));
        assertProblem(fromDecoy, 400, "VALIDATION_ERROR");
        assertThat(fromDecoy.getBody().get("errors").get(0).get("field").asText()).isEqualTo("newPassword");
        assertThat(withoutTraceId(fromDecoy.getBody())).isEqualTo(withoutTraceId(fromReal.getBody()));

        // (d) các bước trên không tiêu hao lượt
        List<ResponseEntity<JsonNode>> wrongs = List.of(
                post("/api/v1/auth/register/verify", registration(decoy, "000000", "dev-2")),
                post("/api/v1/auth/register/verify", registration(real, wrongOtp(fresh), "dev-2")),
                post("/api/v1/auth/password/reset", Map.of("challengeId", resetDecoy.get("challengeId").asText(),
                        "otp", "000000", "newPassword", PASSWORD)),
                post("/api/v1/auth/password/reset", Map.of("challengeId", resetReal.get("challengeId").asText(),
                        "otp", wrongOtp(taken), "newPassword", PASSWORD)));
        for (ResponseEntity<JsonNode> response : wrongs) {
            assertProblem(response, 422, "CHALLENGE_INVALID");
            assertThat(response.getBody().get("params").get("attemptsRemaining").asInt()).isEqualTo(4);
        }
    }

    @Test
    @DisplayName("TC-ACC-038: challenge giả bị thay khi gửi lại, gắn mục đích, hết lượt và hết hạn như challenge thật")
    void decoyLifecycleMatchesReal() {
        String taken = newPhone();
        String fresh = newPhone();
        register(taken, "dev-1");
        clock.advance(Duration.ofSeconds(30));
        JsonNode g1 = post("/api/v1/auth/register", Map.of("phone", taken)).getBody();
        JsonNode r1 = post("/api/v1/auth/register", Map.of("phone", fresh)).getBody();

        // (a) gửi lại: challenge cũ (giả và thật) bị thay
        clock.advance(Duration.ofSeconds(30));
        JsonNode g2 = post("/api/v1/auth/register", Map.of("phone", taken)).getBody();
        JsonNode r2 = post("/api/v1/auth/register", Map.of("phone", fresh)).getBody();
        assertSameNoAttempts(complete(g1, "000000"), complete(r1, wrongOtp(fresh)));
        // (b) hết lượt
        for (int remaining = 4; remaining >= 0; remaining--) {
            ResponseEntity<JsonNode> fromDecoy = complete(g2, "000000");
            ResponseEntity<JsonNode> fromReal = complete(r2, wrongOtp(fresh));
            assertThat(fromDecoy.getBody().get("params").get("attemptsRemaining").asInt()).isEqualTo(remaining);
            assertThat(withoutTraceId(fromDecoy.getBody())).isEqualTo(withoutTraceId(fromReal.getBody()));
        }
        assertSameNoAttempts(complete(g2, "000000"), complete(r2, wrongOtp(fresh)));

        // (c) dùng ở endpoint của mục đích khác: không có attemptsRemaining, không tiêu hao lượt; (d)
        clock.advance(Duration.ofSeconds(30));
        JsonNode g3 = post("/api/v1/auth/register", Map.of("phone", taken)).getBody();
        JsonNode r3 = post("/api/v1/auth/register", Map.of("phone", fresh)).getBody();
        for (String endpoint : List.of("/api/v1/auth/password/reset", "/api/v1/auth/login/verify")) {
            List<ResponseEntity<JsonNode>> pair = new ArrayList<>();
            for (JsonNode c : List.of(g3, r3)) {
                Map<String, Object> body = new HashMap<>(Map.of("challengeId", c.get("challengeId").asText(),
                        "otp", "000000"));
                body.put(endpoint.endsWith("reset") ? "newPassword" : "deviceFingerprint",
                        endpoint.endsWith("reset") ? PASSWORD : "dev-3");
                pair.add(post(endpoint, body));
            }
            assertSameNoAttempts(pair.get(0), pair.get(1));
        }
        assertThat(complete(g3, "000000").getBody().get("params").get("attemptsRemaining").asInt()).isEqualTo(4);
        assertThat(complete(r3, wrongOtp(fresh)).getBody().get("params").get("attemptsRemaining").asInt()).isEqualTo(4);

        // (e) hết hạn theo đồng hồ của ứng dụng
        clock.advance(Duration.ofSeconds(30));
        JsonNode g4 = post("/api/v1/auth/register", Map.of("phone", taken)).getBody();
        JsonNode r4 = post("/api/v1/auth/register", Map.of("phone", fresh)).getBody();
        clock.advance(Duration.ofMinutes(3));
        assertSameNoAttempts(complete(g4, "000000"), complete(r4, wrongOtp(fresh)));

        // (f) quên mật khẩu: SĐT không có tài khoản (giả) và SĐT ACTIVE (thật)
        freshIp(); // giới hạn otp-verify-ip đếm theo thời gian thật
        String unknown = newPhone();
        JsonNode fg1 = post("/api/v1/auth/password/forgot", Map.of("phone", unknown)).getBody();
        JsonNode fr1 = post("/api/v1/auth/password/forgot", Map.of("phone", taken)).getBody();
        clock.advance(Duration.ofSeconds(30));
        JsonNode fg2 = post("/api/v1/auth/password/forgot", Map.of("phone", unknown)).getBody();
        JsonNode fr2 = post("/api/v1/auth/password/forgot", Map.of("phone", taken)).getBody();
        assertSameNoAttempts(reset(fg1, "000000"), reset(fr1, wrongOtp(taken)));
        for (int remaining = 4; remaining >= 0; remaining--) {
            ResponseEntity<JsonNode> fromDecoy = reset(fg2, "000000");
            assertThat(fromDecoy.getBody().get("params").get("attemptsRemaining").asInt()).isEqualTo(remaining);
            assertThat(withoutTraceId(fromDecoy.getBody())).isEqualTo(withoutTraceId(reset(fr2, wrongOtp(taken)).getBody()));
        }
        assertSameNoAttempts(reset(fg2, "000000"), reset(fr2, wrongOtp(taken)));
    }

    @Test
    @DisplayName("TC-ACC-038 (BR-11 d): cấp challenge giả vô hiệu challenge thật cũ; cấp challenge thật vô hiệu challenge giả cũ")
    void decoyAndRealSupersedeEachOther() {
        freshIp();
        // Thật → giả: tài khoản ACTIVE xin đặt lại, rồi bị khoá và xin lại (nhận challenge giả)
        String phone = newPhone();
        register(phone, "dev-1");
        clock.advance(Duration.ofSeconds(30));
        JsonNode real = post("/api/v1/auth/password/forgot", Map.of("phone", phone)).getBody();
        String otp = otpsTo(phone).get(0);
        setStatus(phone, "LOCKED");
        clock.advance(Duration.ofSeconds(30));
        post("/api/v1/auth/password/forgot", Map.of("phone", phone));
        setStatus(phone, "ACTIVE");
        ResponseEntity<JsonNode> superseded = reset(real, otp);
        assertProblem(superseded, 422, "CHALLENGE_INVALID");
        assertThat(superseded.getBody().path("params").has("attemptsRemaining")).isFalse();

        // Giả → thật: SĐT chưa có tài khoản xin đặt lại (giả), rồi đăng ký và xin lại (thật)
        String later = newPhone();
        JsonNode decoy = post("/api/v1/auth/password/forgot", Map.of("phone", later)).getBody();
        register(later, "dev-1");
        clock.advance(Duration.ofSeconds(30));
        assertThat(post("/api/v1/auth/password/forgot", Map.of("phone", later)).getStatusCode().value()).isEqualTo(201);
        ResponseEntity<JsonNode> oldDecoy = reset(decoy, "000000");
        assertProblem(oldDecoy, 422, "CHALLENGE_INVALID");
        assertThat(oldDecoy.getBody().path("params").has("attemptsRemaining")).isFalse();
    }

    ResponseEntity<JsonNode> complete(JsonNode challenge, String otp) {
        return post("/api/v1/auth/register/verify", registration(challenge, otp, "dev-2"));
    }

    ResponseEntity<JsonNode> reset(JsonNode challenge, String otp) {
        return post("/api/v1/auth/password/reset", Map.of("challengeId", challenge.get("challengeId").asText(),
                "otp", otp, "newPassword", "mat-khau-moi-dai-hon"));
    }

    static void assertSameNoAttempts(ResponseEntity<JsonNode> fromDecoy, ResponseEntity<JsonNode> fromReal) {
        assertProblem(fromDecoy, 422, "CHALLENGE_INVALID");
        assertThat(fromDecoy.getBody().path("params").has("attemptsRemaining")).isFalse();
        assertThat(withoutTraceId(fromDecoy.getBody())).isEqualTo(withoutTraceId(fromReal.getBody()));
    }

    // ================= Đăng nhập =================

    @Test
    @DisplayName("TC-ACC-040, 041: đăng nhập thiết bị đã biết; sai SĐT và sai mật khẩu không phân biệt được")
    void loginFromKnownDeviceAndIndistinguishableFailures() {
        String phone = newPhone();
        register(phone, "dev-1");
        clock.advance(Duration.ofMinutes(10));

        ResponseEntity<JsonNode> ok = login(phone, PASSWORD, "dev-1");
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(otpsTo(phone)).hasSize(1); // chỉ có OTP lúc đăng ký
        assertThat(jdbc.sql("select last_seen_at from identity.device where customer_id = ?").param(customerId(phone))
                .query(OffsetDateTime.class).single().toInstant()).isEqualTo(clock.instant());

        ResponseEntity<JsonNode> wrongPassword = login(phone, "sai-mat-khau-roi", "dev-1");
        ResponseEntity<JsonNode> unknownPhone = login(newPhone(), PASSWORD, "dev-1");
        assertProblem(wrongPassword, 401, "INVALID_CREDENTIALS");
        assertProblem(unknownPhone, 401, "INVALID_CREDENTIALS");
        assertThat(withoutTraceId(wrongPassword.getBody())).isEqualTo(withoutTraceId(unknownPhone.getBody()));
    }

    @Test
    @DisplayName("TC-ACC-042, 043: khoá tạm sau 5 lần sai, không cộng khi đang khoá, hết 15 phút thì vào được; đúng thì bộ đếm về 0")
    void temporaryLockout() {
        String phone = newPhone();
        register(phone, "dev-1");
        UUID id = customerId(phone);

        for (int i = 0; i < 4; i++) assertProblem(login(phone, "sai-mat-khau-roi", "dev-1"), 401, "INVALID_CREDENTIALS");
        assertThat(login(phone, PASSWORD, "dev-1").getStatusCode().value()).isEqualTo(200);
        assertThat(count("select failed_count from identity.credential where customer_id = ?", id)).isZero();

        for (int i = 0; i < 5; i++) assertProblem(login(phone, "sai-mat-khau-roi", "dev-1"), 401, "INVALID_CREDENTIALS");
        ResponseEntity<JsonNode> locked = login(phone, PASSWORD, "dev-1");
        assertProblem(locked, 403, "ACCOUNT_TEMP_LOCKED");
        assertThat(locked.getBody().get("params").get("retryAfterSeconds").asLong()).isEqualTo(900);
        assertThat(locked.getHeaders().getFirst("Retry-After")).isEqualTo("900");
        assertProblem(login(phone, "sai-mat-khau-roi", "dev-1"), 403, "ACCOUNT_TEMP_LOCKED");
        assertThat(count("select failed_count from identity.credential where customer_id = ?", id)).isEqualTo(5);
        // TC-ACC-048 b: đang khoá tạm + thiết bị mới + mật khẩu đúng → ACCOUNT_TEMP_LOCKED, không OTP
        assertProblem(login(phone, PASSWORD, "dev-moi"), 403, "ACCOUNT_TEMP_LOCKED");
        assertThat(otpsTo(phone)).hasSize(1);

        clock.advance(Duration.ofMinutes(15));
        assertThat(login(phone, PASSWORD, "dev-1").getStatusCode().value()).isEqualTo(200);
        assertThat(count("select failed_count from identity.credential where customer_id = ?", id)).isZero();
    }

    @Test
    @DisplayName("TC-ACC-042 (đồng thời): N mật khẩu sai cùng một mật khẩu đúng không kiểm mật khẩu quá ngưỡng")
    void concurrentWrongPasswordsCannotExceedLockout() throws Exception {
        String phone = newPhone();
        register(phone, "dev-1");
        UUID id = customerId(phone);
        List<Callable<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < 10; i++) calls.add(() -> login(phone, "sai-mat-khau-roi", "dev-1").getStatusCode().value());
        calls.add(() -> login(phone, PASSWORD, "dev-1").getStatusCode().value());

        List<Integer> statuses = inParallel(calls.toArray(Callable[]::new));

        // Mỗi 401 và 200 là một lần chạy Argon2; 403 là bị từ chối khi đang khoá, không kiểm mật khẩu
        long checked = statuses.stream().filter(s -> s == 401 || s == 200).count();
        assertThat(checked).as("statuses %s", statuses).isLessThanOrEqualTo(5);
        assertThat(statuses).allMatch(s -> s == 401 || s == 200 || s == 403);
        assertThat(statuses.get(10)).isIn(200, 403);
        assertThat(count("select failed_count from identity.credential where customer_id = ?", id))
                .isLessThanOrEqualTo(5);
    }

    @Test
    @DisplayName("TC-ACC-042 (đồng thời): mật khẩu đúng chỉ gỡ khoá nó tự đặt, không gỡ khoá do lần sai đồng thời đặt")
    void correctPasswordKeepsLockSetByConcurrentFailures() {
        String phone = newPhone();
        register(phone, "dev-1");
        UUID id = customerId(phone);
        Instant now = clock.instant();
        Duration lock = Duration.ofMinutes(15);
        // Xen kẽ cố định: 1 sai, rồi lượt của mật khẩu đúng, rồi 3 sai (lần sai cuối đạt ngưỡng và đặt khoá)
        customers.reserveAttempt(id, now, 5, lock).orElseThrow();
        CustomerStore.Credential correct = customers.reserveAttempt(id, now, 5, lock).orElseThrow();
        for (int i = 0; i < 3; i++) customers.reserveAttempt(id, now, 5, lock).orElseThrow();
        assertThat(customers.reserveAttempt(id, now, 5, lock)).as("đang khoá: không cấp lượt").isEmpty();
        customers.passwordAccepted(id, correct);
        assertThat(jdbc.sql("select failed_count || ':' || (locked_until is not null) from identity.credential "
                + "where customer_id = ?").param(id).query(String.class).single()).isEqualTo("3:true");

        // Mật khẩu đúng tự đạt ngưỡng: khoá đó là của nó, được gỡ
        String other = newPhone();
        register(other, "dev-1");
        UUID otherId = customerId(other);
        for (int i = 0; i < 4; i++) customers.reserveAttempt(otherId, now, 5, lock).orElseThrow();
        CustomerStore.Credential last = customers.reserveAttempt(otherId, now, 5, lock).orElseThrow();
        assertThat(last.lockedUntil()).isNotNull();
        customers.passwordAccepted(otherId, last);
        assertThat(jdbc.sql("select failed_count || ':' || (locked_until is not null) from identity.credential "
                + "where customer_id = ?").param(otherId).query(String.class).single()).isEqualTo("0:false");
    }

    @Test
    @DisplayName("TC-ACC-044, 048, 049, 055: tài khoản LOCKED/CLOSED, thứ tự ưu tiên lỗi, thu hồi phiên, mở khoá")
    void accountStatusAndErrorPriority() {
        String phone = newPhone();
        JsonNode session = register(phone, "dev-1");
        setStatus(phone, "LOCKED");

        // BR-05: mật khẩu sai → INVALID_CREDENTIALS (không lộ trạng thái); đúng → ACCOUNT_LOCKED, không OTP dù thiết bị mới
        assertProblem(login(phone, "sai-mat-khau-roi", "dev-1"), 401, "INVALID_CREDENTIALS");
        assertProblem(login(phone, PASSWORD, "dev-moi"), 403, "ACCOUNT_LOCKED");
        assertThat(otpsTo(phone)).hasSize(1);
        assertProblem(login("090000001", "x", "dev-1"), 400, "VALIDATION_ERROR");
        // FR-31: tài khoản bị khoá thì không làm mới được phiên
        assertProblem(refresh(session.get("refreshToken").asText()), 401, "UNAUTHENTICATED");

        setStatus(phone, "ACTIVE");
        ResponseEntity<JsonNode> unlocked = login(phone, PASSWORD, "dev-1");
        assertThat(unlocked.getStatusCode().value()).isEqualTo(200);
        assertProblem(refresh(session.get("refreshToken").asText()), 401, "UNAUTHENTICATED");

        setStatus(phone, "CLOSED");
        // TC-ACC-055 nhánh CLOSED: không làm mới được phiên
        assertProblem(refresh(unlocked.getBody().get("refreshToken").asText()), 401, "UNAUTHENTICATED");
        ResponseEntity<JsonNode> closed = login(phone, PASSWORD, "dev-1");
        ResponseEntity<JsonNode> unknown = login(newPhone(), PASSWORD, "dev-1");
        assertProblem(closed, 401, "INVALID_CREDENTIALS");
        assertThat(withoutTraceId(closed.getBody())).isEqualTo(withoutTraceId(unknown.getBody()));
    }

    @Test
    @DisplayName("TC-ACC-045, 046, 047, 031: thiết bị mới phải qua OTP; sai mật khẩu không gửi OTP; OTP không dùng lại được")
    void newDeviceRequiresOtp() {
        String phone = newPhone();
        register(phone, "dev-1");

        assertProblem(login(phone, "sai-mat-khau-roi", "dev-2"), 401, "INVALID_CREDENTIALS");
        assertThat(otpsTo(phone)).hasSize(1);
        assertThat(count("select failed_count from identity.credential where customer_id = ?", customerId(phone)))
                .isEqualTo(1);

        ResponseEntity<JsonNode> challenged = login(phone, PASSWORD, "dev-2");
        assertProblem(challenged, 422, "CHALLENGE_REQUIRED");
        JsonNode params = challenged.getBody().get("params");
        assertThat(fieldNames(params)).containsExactlyInAnyOrder("challengeId", "factor", "expiresAt",
                "destinationMasked", "resendAfter", "attemptsRemaining");
        assertThat(challenged.getBody().has("accessToken")).isFalse();
        assertThat(otpsTo(phone)).hasSize(2);

        Map<String, Object> verify = Map.of("challengeId", params.get("challengeId").asText(),
                "otp", otpsTo(phone).get(0), "deviceFingerprint", "dev-2");
        ResponseEntity<JsonNode> verified = post("/api/v1/auth/login/verify", verify);
        assertThat(verified.getStatusCode().value()).isEqualTo(200);
        assertThat(verified.getBody().has("accessToken")).isTrue();
        List<Message> notices = noticesTo(phone, "NEW_DEVICE_LOGIN");
        assertThat(notices).hasSize(1);
        assertThat(notices.get(0).toString()).doesNotContain(PASSWORD).doesNotContain(otpsTo(phone).get(0));

        assertProblem(post("/api/v1/auth/login/verify", verify), 422, "CHALLENGE_INVALID");
        assertThat(login(phone, PASSWORD, "dev-2").getStatusCode().value()).isEqualTo(200);
        assertThat(otpsTo(phone)).hasSize(2);
    }

    @Test
    @DisplayName("TC-ACC-080: yêu cầu đăng nhập thứ 21 từ một IP trong một phút bị chặn")
    void loginIsRateLimitedPerIp() {
        String phone = newPhone();
        String registered = newPhone();
        register(registered, "dev-1");
        for (int i = 1; i <= 20; i++) assertProblem(login(phone, "x", "dev-1"), 401, "INVALID_CREDENTIALS");
        ResponseEntity<JsonNode> limited = login(registered, "x", "dev-1");
        assertProblem(limited, 429, "RATE_LIMITED");
        assertThat(Long.parseLong(limited.getHeaders().getFirst("Retry-After"))).isBetween(1L, 60L);
        // yêu cầu bị chặn không chạm tới bộ đếm sai của tài khoản
        assertThat(count("select failed_count from identity.credential where customer_id = ?", customerId(registered)))
                .isZero();
    }

    // ================= Phiên =================

    @Test
    @DisplayName("TC-ACC-050: access token ký ES256, kiểm được bằng JWKS, hết hạn đúng sau 5 phút")
    void accessTokenIsEs256AndExpiresAfterFiveMinutes() throws Exception {
        String phone = newPhone();
        JsonNode session = register(phone, "dev-1");
        String accessToken = session.get("accessToken").asText();

        SignedJWT jwt = SignedJWT.parse(accessToken);
        assertThat(jwt.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.ES256);
        JsonNode jwks = rest.getForObject("/.well-known/jwks.json", JsonNode.class);
        ECKey key = (ECKey) JWKSet.parse(jwks.toString()).getKeyByKeyId(jwt.getHeader().getKeyID());
        assertThat(key.isPrivate()).isFalse();
        assertThat(jwt.verify(new ECDSAVerifier(key))).isTrue();
        assertThat(jwt.getJWTClaimsSet().getSubject()).isEqualTo(customerId(phone).toString());
        assertThat(jwt.getJWTClaimsSet().getStringClaim("sid")).isNotBlank();
        assertThat(jwt.getJWTClaimsSet().getExpirationTime().getTime()
                - jwt.getJWTClaimsSet().getIssueTime().getTime()).isEqualTo(300_000);
        assertThat(Instant.parse(session.get("accessTokenExpiresAt").asText()))
                .isEqualTo(jwt.getJWTClaimsSet().getExpirationTime().toInstant());

        clock.advance(Duration.ofSeconds(299));
        assertThat(get("/api/v1/me/devices", accessToken).getStatusCode().value()).isEqualTo(200);
        clock.advance(Duration.ofSeconds(1));
        assertProblem(get("/api/v1/me/devices", accessToken), 401, "TOKEN_EXPIRED");
        assertProblem(get("/api/v1/me/devices", null), 401, "UNAUTHENTICATED");
        assertProblem(get("/api/v1/me/devices", accessToken.substring(0, accessToken.length() - 4) + "AAAA"),
                401, "UNAUTHENTICATED");
    }

    @Test
    @DisplayName("TC-ACC-051, 052: làm mới xoay vòng token; dùng lại token cũ thu hồi cả family")
    void refreshRotatesAndReuseRevokesFamily() {
        String phone = newPhone();
        String first = register(phone, "dev-1").get("refreshToken").asText();
        clock.advance(Duration.ofMinutes(5));
        double reuseBefore = metric("identity_refresh_reuse");

        ResponseEntity<JsonNode> rotated = refresh(first);
        assertThat(rotated.getStatusCode().value()).isEqualTo(200);
        String second = rotated.getBody().get("refreshToken").asText();
        assertThat(second).isNotEqualTo(first);
        // R1 được đánh dấu đã dùng (ST-13)
        assertThat(count("select count(*) from identity.refresh_token where customer_id = ? and used_at is not null",
                customerId(phone))).isEqualTo(1);
        assertThat(get("/api/v1/me/devices", rotated.getBody().get("accessToken").asText()).getStatusCode().value())
                .isEqualTo(200);

        assertProblem(refresh(first), 401, "UNAUTHENTICATED");
        assertProblem(refresh(second), 401, "UNAUTHENTICATED");
        assertThat(count("select count(*) from outbox where topic = 'audit.records' and event_key = ? "
                + "and payload->>'action' = 'REFRESH_TOKEN_REUSED'", customerId(phone).toString())).isEqualTo(1);
        // EV-09 / TC-ACC-052: bộ đếm identity.refresh.reuse tăng đúng 1
        assertThat(metric("identity_refresh_reuse") - reuseBefore).isEqualTo(1.0);
        assertProblem(refresh("rt_khong-ton-tai"), 401, "UNAUTHENTICATED");
    }

    @Test
    @DisplayName("TC-ACC-012: hai lần làm mới đồng thời bằng cùng token: đúng một lần thắng")
    void concurrentRefreshHasOneWinner() throws Exception {
        String token = register(newPhone(), "dev-1").get("refreshToken").asText();
        List<ResponseEntity<JsonNode>> responses = inParallel(() -> refresh(token), () -> refresh(token));
        assertThat(responses.stream().map(r -> r.getStatusCode().value()).toList()).containsExactlyInAnyOrder(200, 401);
        // reuse_grace = 0: lần thua là dùng lại nên cả family bị thu hồi, token mới của lần thắng cũng hết dùng được
        ResponseEntity<JsonNode> winner = responses.stream().filter(r -> r.getStatusCode().value() == 200).findFirst()
                .orElseThrow();
        assertProblem(refresh(winner.getBody().get("refreshToken").asText()), 401, "UNAUTHENTICATED");
    }

    @Test
    @DisplayName("TC-ACC-053: hết hạn do không hoạt động (30 phút) và hạn tuyệt đối (30 ngày)")
    void idleAndAbsoluteExpiry() {
        String token = register(newPhone(), "dev-1").get("refreshToken").asText();
        clock.advance(Duration.ofMinutes(30).minusSeconds(1));
        ResponseEntity<JsonNode> justInTime = refresh(token);
        assertThat(justInTime.getStatusCode().value()).isEqualTo(200);
        clock.advance(Duration.ofMinutes(30));
        assertProblem(refresh(justInTime.getBody().get("refreshToken").asText()), 401, "UNAUTHENTICATED");

        // Hoạt động liên tục: vẫn hết hạn sau 30 ngày kể từ lúc đăng nhập
        Instant loginAt = clock.instant();
        String active = register(newPhone(), "dev-1").get("refreshToken").asText();
        Instant absolute = loginAt.plus(Duration.ofDays(30));
        while (clock.instant().plus(Duration.ofMinutes(20)).isBefore(absolute)) {
            clock.advance(Duration.ofMinutes(20));
            JsonNode next = refresh(active).getBody();
            active = next.get("refreshToken").asText();
            assertThat(Instant.parse(next.get("refreshTokenExpiresAt").asText())).isBeforeOrEqualTo(absolute);
        }
        clock.advance(Duration.between(clock.instant(), absolute).plusSeconds(1));
        assertProblem(refresh(active), 401, "UNAUTHENTICATED");
    }

    @Test
    @DisplayName("TC-ACC-054: đăng xuất chỉ thu hồi phiên hiện tại")
    void logoutRevokesOnlyCurrentSession() {
        String phone = newPhone();
        JsonNode first = register(phone, "dev-1");
        JsonNode second = loginNewDevice(phone, "dev-2");

        assertThat(post("/api/v1/auth/logout", null, first.get("accessToken").asText()).getStatusCode().value())
                .isEqualTo(204);
        assertProblem(refresh(first.get("refreshToken").asText()), 401, "UNAUTHENTICATED");
        assertThat(refresh(second.get("refreshToken").asText()).getStatusCode().value()).isEqualTo(200);
        assertProblem(post("/api/v1/auth/logout", null, null), 401, "UNAUTHENTICATED");
    }

    // ================= Mật khẩu =================

    @Test
    @DisplayName("TC-ACC-060, 061, 062: quên mật khẩu không lộ SĐT; đặt lại thu hồi mọi phiên và gỡ khoá tạm")
    void passwordReset() {
        String phone = newPhone();
        JsonNode first = register(phone, "dev-1");
        JsonNode second = loginNewDevice(phone, "dev-2");
        for (int i = 0; i < 3; i++) login(phone, "sai-mat-khau-roi", "dev-1");
        int otpsBefore = otpsTo(phone).size();

        String unknown = newPhone();
        ResponseEntity<JsonNode> forUnknown = post("/api/v1/auth/password/forgot", Map.of("phone", unknown));
        ResponseEntity<JsonNode> forKnown = post("/api/v1/auth/password/forgot", Map.of("phone", phone));
        assertThat(forUnknown.getStatusCode().value()).isEqualTo(201);
        assertThat(forKnown.getStatusCode().value()).isEqualTo(201);
        assertThat(fieldNames(forUnknown.getBody())).isEqualTo(fieldNames(forKnown.getBody()));
        assertThat(otpsTo(unknown)).isEmpty();
        assertThat(otpsTo(phone)).hasSize(otpsBefore + 1);
        String id = forKnown.getBody().get("challengeId").asText();
        String otp = otpsTo(phone).get(0);

        // TC-062: mật khẩu sai chính sách không tiêu hao lượt
        assertProblem(post("/api/v1/auth/password/reset", Map.of("challengeId", id, "otp", otp, "newPassword", "1234567")),
                400, "VALIDATION_ERROR");
        String newPassword = "mat-khau-moi-dai-hon";
        assertThat(post("/api/v1/auth/password/reset", Map.of("challengeId", id, "otp", otp, "newPassword", newPassword))
                .getStatusCode().value()).isEqualTo(204);
        // BR-08: gỡ khoá tạm ngay khi đặt lại (kiểm trước mọi lần đăng nhập, vì đăng nhập cũng đổi bộ đếm)
        assertThat(jdbc.sql("select failed_count || ':' || coalesce(locked_until::text, 'null') "
                + "from identity.credential where customer_id = ?").param(customerId(phone)).query(String.class).single())
                .isEqualTo("0:null");

        assertProblem(login(phone, PASSWORD, "dev-1"), 401, "INVALID_CREDENTIALS");
        assertProblem(refresh(first.get("refreshToken").asText()), 401, "UNAUTHENTICATED");
        assertProblem(refresh(second.get("refreshToken").asText()), 401, "UNAUTHENTICATED");
        assertThat(noticesTo(phone, "PASSWORD_CHANGED")).hasSize(1);
        assertThat(login(phone, newPassword, "dev-1").getStatusCode().value()).isEqualTo(200);

        // tài khoản LOCKED không nhận OTP nhưng phản hồi giống hệt
        setStatus(phone, "LOCKED");
        clock.advance(Duration.ofSeconds(30));
        int before = otpsTo(phone).size();
        ResponseEntity<JsonNode> forLocked = post("/api/v1/auth/password/forgot", Map.of("phone", phone));
        assertThat(forLocked.getStatusCode().value()).isEqualTo(201);
        assertThat(fieldNames(forLocked.getBody())).isEqualTo(fieldNames(forKnown.getBody()));
        assertThat(otpsTo(phone)).hasSize(before);
    }

    @Test
    @DisplayName("TC-ACC-063: đổi mật khẩu cần mật khẩu hiện tại, khác mật khẩu cũ, thu hồi phiên khác")
    void changePassword() {
        String phone = newPhone();
        JsonNode current = register(phone, "dev-1");
        JsonNode other = loginNewDevice(phone, "dev-2");
        String token = current.get("accessToken").asText();
        String newPassword = "mat-khau-moi-dai-hon";

        assertProblem(post("/api/v1/me/password", Map.of("currentPassword", "sai-mat-khau-roi", "newPassword", newPassword), token),
                401, "INVALID_CREDENTIALS");
        assertThat(count("select failed_count from identity.credential where customer_id = ?", customerId(phone)))
                .isEqualTo(1);
        assertProblem(post("/api/v1/me/password", Map.of("currentPassword", PASSWORD, "newPassword", PASSWORD), token),
                400, "VALIDATION_ERROR");
        assertProblem(post("/api/v1/me/password", Map.of("currentPassword", PASSWORD, "newPassword", newPassword), null),
                401, "UNAUTHENTICATED");

        assertThat(post("/api/v1/me/password", Map.of("currentPassword", PASSWORD, "newPassword", newPassword), token)
                .getStatusCode().value()).isEqualTo(204);
        assertProblem(refresh(other.get("refreshToken").asText()), 401, "UNAUTHENTICATED");
        assertThat(refresh(current.get("refreshToken").asText()).getStatusCode().value()).isEqualTo(200);
        assertThat(noticesTo(phone, "PASSWORD_CHANGED")).hasSize(1);
        assertThat(login(phone, newPassword, "dev-1").getStatusCode().value()).isEqualTo(200);
    }

    // ================= Số điện thoại =================

    @Test
    @DisplayName("TC-ACC-065..068: đổi SĐT cần eKYC, khuôn mặt đạt rồi OTP tới SĐT mới; SĐT trùng bị từ chối")
    void changePhone() throws Exception {
        String phone = newPhone();
        String newPhone = newPhone();
        String taken = newPhone();
        register(taken, "dev-x");
        JsonNode current = register(phone, "dev-1");
        JsonNode other = loginNewDevice(phone, "dev-2");
        String token = current.get("accessToken").asText();
        UUID customerId = customerId(phone);
        Map<String, Object> otpChallengeRequest = Map.of("purpose", "CHANGE_PHONE", "factor", "OTP",
                "payload", Map.of("newPhone", newPhone));
        Map<String, Object> faceChallengeRequest = Map.of("purpose", "CHANGE_PHONE", "factor", "FACE",
                "payload", Map.of("newPhone", newPhone));

        // TC-068: chưa eKYC
        assertProblem(post("/api/v1/challenges", faceChallengeRequest, token), 403, "KYC_REQUIRED");
        assertProblem(post("/api/v1/challenges", otpChallengeRequest, token), 403, "KYC_REQUIRED");
        assertProblem(post("/api/v1/me/phone", Map.of("newPhone", newPhone, "faceChallengeId", UUID.randomUUID().toString(),
                "otpChallengeId", UUID.randomUUID().toString(), "otp", "123456"), token), 403, "KYC_REQUIRED");

        jdbc.sql("update identity.customer set kyc_tier = 1 where id = ?").param(customerId).update();

        // TC-067: chưa qua khuôn mặt thì không gửi OTP tới SĐT mới
        ResponseEntity<JsonNode> face = post("/api/v1/challenges", faceChallengeRequest, token);
        assertThat(face.getStatusCode().value()).isEqualTo(201);
        assertThat(face.getBody().get("factor").asText()).isEqualTo("FACE");
        assertThat(face.getBody().has("destinationMasked")).isFalse();
        String faceId = face.getBody().get("challengeId").asText();
        assertProblem(post("/api/v1/challenges", otpChallengeRequest, token), 422, "CHALLENGE_REQUIRED");
        assertThat(otpsTo(newPhone)).isEmpty();
        assertProblem(post("/api/v1/me/phone", Map.of("newPhone", newPhone, "faceChallengeId", faceId,
                "otpChallengeId", UUID.randomUUID().toString(), "otp", "123456"), token), 422, "CHALLENGE_INVALID");

        // Xác thực khuôn mặt thuộc F-ACC-02 (OQ-028): dựng trạng thái "đã đạt" bằng cách ghi DB
        jdbc.sql("update identity.otp_challenge set consumed_at = ? where id = ?")
                .params(OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), UUID.fromString(faceId)).update();

        ResponseEntity<JsonNode> otpChallenge = post("/api/v1/challenges", otpChallengeRequest, token);
        assertThat(otpChallenge.getStatusCode().value()).isEqualTo(201);
        assertThat(otpsTo(newPhone)).hasSize(1);
        assertThat(otpsTo(phone)).hasSize(2); // đăng ký + thiết bị mới; không có OTP đổi SĐT tới SĐT cũ
        String otpId = otpChallenge.getBody().get("challengeId").asText();

        // TC-066: khuôn mặt cấp cho SĐT khác không dùng được; SĐT đã thuộc tài khoản khác
        assertProblem(post("/api/v1/me/phone", Map.of("newPhone", taken, "faceChallengeId", faceId,
                "otpChallengeId", otpId, "otp", otpsTo(newPhone).get(0)), token), 422, "CHALLENGE_INVALID");
        UUID faceForTaken = UUID.randomUUID();
        jdbc.sql("insert into identity.otp_challenge (id, customer_id, purpose, factor, payload_hash, created_at, "
                        + "expires_at, consumed_at) values (?, ?, 'CHANGE_PHONE', 'FACE', ?, ?, ?, ?)")
                .params(faceForTaken, customerId, OtpCodes.sha256("CHANGE_PHONE|" + e164(taken)), ts(clock.instant()),
                        ts(clock.instant().plusSeconds(180)), ts(clock.instant())).update();
        assertProblem(post("/api/v1/me/phone", Map.of("newPhone", taken, "faceChallengeId", faceForTaken.toString(),
                "otpChallengeId", otpId, "otp", "123456"), token), 409, "PHONE_ALREADY_REGISTERED");
        assertThat(jdbc.sql("select phone from identity.customer where id = ?").param(customerId).query(String.class)
                .single()).isEqualTo(e164(phone));
        assertThat(count("select count(*) from outbox where event_type = 'CustomerUpdated' and event_key = ?",
                customerId.toString())).isZero();

        // TC-065: thành công
        assertThat(post("/api/v1/me/phone", Map.of("newPhone", newPhone, "faceChallengeId", faceId,
                "otpChallengeId", otpId, "otp", otpsTo(newPhone).get(0)), token).getStatusCode().value()).isEqualTo(204);
        assertProblem(login(phone, PASSWORD, "dev-1"), 401, "INVALID_CREDENTIALS");
        assertThat(login(newPhone, PASSWORD, "dev-1").getStatusCode().value()).isEqualTo(200);
        assertProblem(refresh(other.get("refreshToken").asText()), 401, "UNAUTHENTICATED");
        assertThat(refresh(current.get("refreshToken").asText()).getStatusCode().value()).isEqualTo(200);
        assertThat(noticesTo(phone, "PHONE_CHANGED")).hasSize(1);
        assertThat(noticesTo(newPhone, "PHONE_CHANGED")).hasSize(1);
        JsonNode updated = eventsFor("identity.events", customerId.toString(), 2).get(1);
        assertThat(updated.get("type").asText()).isEqualTo("CustomerUpdated");
        assertThat(updated.get("aggregateversion").asLong()).isEqualTo(2);
        assertThat(updated.get("data").get("phone").asText()).isEqualTo(e164(newPhone));
    }

    // ================= Thiết bị, đồng ý =================

    @Test
    @DisplayName("TC-ACC-070, 071, 072: danh sách thiết bị, thu hồi thiết bị, đồng ý hiện tại")
    void devicesAndConsents() {
        String phone = newPhone();
        JsonNode current = register(phone, "dev-1");
        JsonNode other = loginNewDevice(phone, "dev-2");
        String token = current.get("accessToken").asText();
        String strangerToken = register(newPhone(), "dev-z").get("accessToken").asText();

        JsonNode devices = get("/api/v1/me/devices", token).getBody().get("items");
        assertThat(devices).hasSize(2);
        List<JsonNode> currentDevices = new ArrayList<>();
        devices.forEach(d -> { if (d.get("isCurrent").asBoolean()) currentDevices.add(d); });
        assertThat(currentDevices).hasSize(1);
        devices.forEach(d -> assertThat(fieldNames(d)).isSubsetOf("deviceId", "label", "lastSeenAt", "isCurrent"));
        assertThat(devices.toString()).doesNotContain("dev-1").doesNotContain("dev-2");
        String otherDeviceId = null;
        for (JsonNode d : devices) if (!d.get("isCurrent").asBoolean()) otherDeviceId = d.get("deviceId").asText();

        // thiết bị của người khác và id không tồn tại: 404, không đổi gì
        assertProblem(delete("/api/v1/me/devices/" + otherDeviceId, strangerToken), 404, "NOT_FOUND");
        assertProblem(delete("/api/v1/me/devices/" + UUID.randomUUID(), token), 404, "NOT_FOUND");
        ResponseEntity<JsonNode> otherRefreshed = refresh(other.get("refreshToken").asText());
        assertThat(otherRefreshed.getStatusCode().value()).isEqualTo(200);

        assertThat(delete("/api/v1/me/devices/" + otherDeviceId, token).getStatusCode().value()).isEqualTo(204);
        // token mới nhất (chưa dùng) của D2 cũng bị thu hồi
        assertProblem(refresh(otherRefreshed.getBody().get("refreshToken").asText()), 401, "UNAUTHENTICATED");
        assertThat(delete("/api/v1/me/devices/" + otherDeviceId, token).getStatusCode().value()).isEqualTo(204);
        assertThat(get("/api/v1/me/devices", token).getBody().get("items")).hasSize(1);
        clock.advance(Duration.ofSeconds(31));
        assertProblem(login(phone, PASSWORD, "dev-2"), 422, "CHALLENGE_REQUIRED");

        jdbc.sql("insert into identity.consent (id, customer_id, purpose, terms_version, granted, ip, user_agent, "
                        + "created_at) values (?, ?, 'TERMS', '2026-01', true, '10.0.0.1', 'ua', ?)")
                .params(UUID.randomUUID(), customerId(phone), ts(clock.instant().minus(Duration.ofDays(300)))).update();
        JsonNode consents = get("/api/v1/me/consents", token).getBody().get("items");
        assertThat(consents).hasSize(1);
        assertThat(consents.get(0).get("purpose").asText()).isEqualTo("TERMS");
        assertThat(consents.get(0).get("termsVersion").asText()).isEqualTo(TERMS);
        assertThat(consents.get(0).get("granted").asBoolean()).isTrue();
    }

    // ================= Challenge giao dịch =================

    @Test
    @DisplayName("TC-ACC-075, 076: challenge P2P gửi OTP tới SĐT đăng ký; xác minh gắn với một consumerRef")
    void transactionChallenge() {
        String phone = newPhone();
        String recipient = newPhone();
        String token = register(phone, "dev-1").get("accessToken").asText();
        Map<String, Object> payload = Map.of("recipientPhone", recipient, "amount", 3_000_000);

        ResponseEntity<JsonNode> created = post("/api/v1/challenges", Map.of("purpose", "P2P", "payload", payload), token);
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        assertThat(otpsTo(phone)).hasSize(2);
        assertThat(otpsTo(recipient)).isEmpty();
        String id = created.getBody().get("challengeId").asText();
        String otp = otpsTo(phone).get(0);

        assertProblem(post("/api/v1/challenges", Map.of("purpose", "P2P", "payload", payload), token), 429, "RATE_LIMITED");
        ResponseEntity<JsonNode> otherPayload = post("/api/v1/challenges",
                Map.of("purpose", "P2P", "payload", Map.of("recipientPhone", recipient, "amount", 4_000_000)), token);
        assertThat(otherPayload.getStatusCode().value()).isEqualTo(201);
        assertProblem(post("/api/v1/challenges", Map.of("purpose", "P2P", "payload", Map.of("amount", 1)), token),
                400, "VALIDATION_ERROR");
        assertProblem(post("/api/v1/challenges", Map.of("purpose", "P2P", "payload", payload), null), 401, "UNAUTHENTICATED");

        String verify = "/internal/challenges/" + id + "/verify";
        String a = customerId(phone).toString(); // dòng a–g: customerId là chủ challenge
        // (d) nội dung khác
        assertProblem(post(verify, Map.of("customerId", a, "otp", otp, "consumerRef", "K1",
                "payload", Map.of("recipientPhone", recipient, "amount", 3_000_001))), 422, "CHALLENGE_INVALID");
        // (f) lần đầu không kèm OTP
        assertProblem(post(verify, Map.of("customerId", a, "consumerRef", "K1", "payload", payload)), 422, "CHALLENGE_INVALID");
        // (a) đúng
        ResponseEntity<JsonNode> ok = post(verify, Map.of("customerId", a, "otp", otp, "consumerRef", "K1", "payload", payload));
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(ok.getBody().get("factor").asText()).isEqualTo("OTP");
        // (b) cùng consumerRef, không cần OTP, kể cả khi challenge đã quá hạn
        clock.advance(Duration.ofMinutes(10));
        assertThat(post(verify, Map.of("customerId", a, "consumerRef", "K1", "payload", payload)).getStatusCode().value())
                .isEqualTo(200);
        // (c) consumerRef khác
        assertProblem(post(verify, Map.of("customerId", a, "otp", otp, "consumerRef", "K2", "payload", payload)), 422,
                "CHALLENGE_INVALID");

        // (e) OTP sai trả số lần còn lại; (g) challenge không phải giao dịch
        String second = otherPayload.getBody().get("challengeId").asText();
        clock.advance(Duration.ofMinutes(-10));
        ResponseEntity<JsonNode> wrong = post("/internal/challenges/" + second + "/verify", Map.of("customerId", a,
                "otp", wrongOtp(phone), "consumerRef", "K3",
                "payload", Map.of("recipientPhone", recipient, "amount", 4_000_000)));
        assertProblem(wrong, 422, "CHALLENGE_INVALID");
        assertThat(wrong.getBody().get("params").get("attemptsRemaining").asInt()).isEqualTo(4);
        String loginChallenge = login(phone, PASSWORD, "dev-9").getBody().get("params").get("challengeId").asText();
        assertProblem(post("/internal/challenges/" + loginChallenge + "/verify", Map.of("customerId", a,
                "otp", otpsTo(phone).get(0), "consumerRef", "K4", "payload", payload)), 422, "CHALLENGE_INVALID");
    }

    @Test
    @DisplayName("TC-ACC-076 h–k: xác minh nội bộ kiểm chủ challenge trước mọi bước khác, cho cả OTP và FACE")
    void transactionChallengeChecksOwner() {
        String phone = newPhone();
        String recipient = newPhone();
        String stranger = newPhone();
        String token = register(phone, "dev-1").get("accessToken").asText();
        register(stranger, "dev-b");
        String a = customerId(phone).toString();
        String b = customerId(stranger).toString();
        Map<String, Object> payload = Map.of("recipientPhone", recipient, "amount", 5_000_000);
        UUID id = UUID.fromString(post("/api/v1/challenges", Map.of("purpose", "P2P", "payload", payload), token)
                .getBody().get("challengeId").asText());
        String otp = otpsTo(phone).get(0);
        String verify = "/internal/challenges/" + id + "/verify";

        // (h) chủ khác, OTP đúng: không tốn lượt, không có attemptsRemaining, không ghi consumer_ref
        ResponseEntity<JsonNode> foreign = post(verify, Map.of("customerId", b, "otp", otp, "consumerRef", "K3",
                "payload", payload));
        assertProblem(foreign, 422, "CHALLENGE_INVALID");
        assertThat(foreign.getBody().path("params").has("attemptsRemaining")).isFalse();
        assertThat(count("select attempts from identity.otp_challenge where id = ?", id)).isZero();
        assertThat(count("select count(*) from identity.otp_challenge where id = ? and consumer_ref is null "
                + "and consumed_at is null", id)).isEqualTo(1);
        // chủ khác với OTP sai cũng không tốn lượt
        assertProblem(post(verify, Map.of("customerId", b, "otp", wrongOtp(phone), "consumerRef", "K3",
                "payload", payload)), 422, "CHALLENGE_INVALID");
        assertThat(count("select attempts from identity.otp_challenge where id = ?", id)).isZero();
        assertThat(post(verify, Map.of("customerId", a, "otp", otp, "consumerRef", "K3", "payload", payload))
                .getStatusCode().value()).isEqualTo(200);
        // (i) sau khi đã dùng: chủ khác với cùng consumerRef không được "xác minh lại"
        assertProblem(post(verify, Map.of("customerId", b, "consumerRef", "K3", "payload", payload)), 422,
                "CHALLENGE_INVALID");
        assertThat(post(verify, Map.of("customerId", a, "consumerRef", "K3", "payload", payload)).getStatusCode().value())
                .isEqualTo(200);

        // (j) challenge FACE đã đạt của A (dựng bằng ghi DB, OQ-028)
        UUID face = UUID.randomUUID();
        Map<String, Object> facePayload = Map.of("recipientPhone", recipient, "amount", 6_000_000);
        jdbc.sql("insert into identity.otp_challenge (id, customer_id, purpose, factor, payload_hash, created_at, "
                        + "expires_at, consumed_at) values (?, ?, 'P2P', 'FACE', ?, ?, ?, ?)")
                .params(face, UUID.fromString(a), OtpCodes.sha256("P2P|" + e164(recipient) + "|6000000"),
                        ts(clock.instant()), ts(clock.instant().plusSeconds(180)), ts(clock.instant())).update();
        String faceVerify = "/internal/challenges/" + face + "/verify";
        assertProblem(post(faceVerify, Map.of("customerId", b, "consumerRef", "K6", "payload", facePayload)), 422,
                "CHALLENGE_INVALID");
        assertThat(count("select count(*) from identity.otp_challenge where id = ? and consumer_ref is null", face))
                .isEqualTo(1);
        ResponseEntity<JsonNode> faceOk = post(faceVerify, Map.of("customerId", a, "consumerRef", "K6",
                "payload", facePayload));
        assertThat(faceOk.getStatusCode().value()).isEqualTo(200);
        assertThat(faceOk.getBody().get("factor").asText()).isEqualTo("FACE");

        // (k) thiếu customerId; customerId không phải UUID
        assertProblem(post(verify, Map.of("otp", otp, "consumerRef", "K7", "payload", payload)), 400, "VALIDATION_ERROR");
        assertProblem(post(verify, Map.of("customerId", "abc", "otp", otp, "consumerRef", "K7", "payload", payload)),
                400, "VALIDATION_ERROR");
    }

    // ================= Audit, rò rỉ dữ liệu =================

    @Test
    @DisplayName("TC-ACC-081: mỗi thao tác bảo mật sinh đúng một AuditRecorded có actor, action, ip, traceId; không chứa bí mật")
    void securityOperationsAreAudited() {
        String phone = newPhone();
        String newPhone = newPhone();
        String newPassword = "mat-khau-moi-dai-hon";
        String changedPassword = "mat-khau-doi-lan-hai";
        newAudits(); // bỏ qua audit của test trước
        List<JsonNode> all = new ArrayList<>();

        register(phone, "dev-1");
        all.addAll(expectOneAudit("đăng ký"));
        assertThat(login(phone, PASSWORD, "dev-1").getStatusCode().value()).isEqualTo(200);
        all.addAll(expectOneAudit("đăng nhập thành công"));
        for (int i = 1; i <= 4; i++) {
            assertProblem(login(phone, "sai-mat-khau-roi", "dev-1"), 401, "INVALID_CREDENTIALS");
            all.addAll(expectOneAudit("đăng nhập sai lần " + i));
        }
        Set<String> actionsBefore = actions(all);
        assertProblem(login(phone, "sai-mat-khau-roi", "dev-1"), 401, "INVALID_CREDENTIALS");
        List<JsonNode> lockAudits = newAudits();
        // Lần sai thứ 5 vừa là "đăng nhập sai" vừa là "khoá tạm"; TC không nói gộp hay tách (TQ1), nên chấp nhận
        // 1 hoặc 2 event, miễn khoá tạm có action riêng
        assertThat(lockAudits).as("khoá tạm").hasSizeBetween(1, 2);
        assertThat(actions(lockAudits)).as("khoá tạm có action riêng").anyMatch(a -> !actionsBefore.contains(a));
        all.addAll(lockAudits);

        clock.advance(Duration.ofSeconds(31));
        JsonNode forgot = post("/api/v1/auth/password/forgot", Map.of("phone", phone)).getBody();
        all.addAll(newAudits()); // yêu cầu OTP không thuộc danh sách của EV-08
        assertThat(post("/api/v1/auth/password/reset", Map.of("challengeId", forgot.get("challengeId").asText(),
                "otp", otpsTo(phone).get(0), "newPassword", newPassword)).getStatusCode().value()).isEqualTo(204);
        all.addAll(expectOneAudit("đặt lại mật khẩu"));

        ResponseEntity<JsonNode> session = login(phone, newPassword, "dev-1");
        assertThat(session.getStatusCode().value()).isEqualTo(200);
        all.addAll(newAudits());
        String token = session.getBody().get("accessToken").asText();
        assertThat(post("/api/v1/me/password", Map.of("currentPassword", newPassword, "newPassword", changedPassword), token)
                .getStatusCode().value()).isEqualTo(204);
        all.addAll(expectOneAudit("đổi mật khẩu"));

        clock.advance(Duration.ofSeconds(31));
        ResponseEntity<JsonNode> challenged = login(phone, changedPassword, "dev-2");
        assertProblem(challenged, 422, "CHALLENGE_REQUIRED");
        assertThat(post("/api/v1/auth/login/verify", Map.of("challengeId",
                challenged.getBody().get("params").get("challengeId").asText(), "otp", otpsTo(phone).get(0),
                "deviceFingerprint", "dev-2")).getStatusCode().value()).isEqualTo(200);
        all.addAll(newAudits());
        String otherDeviceId = null;
        for (JsonNode d : get("/api/v1/me/devices", token).getBody().get("items")) {
            if (!d.get("isCurrent").asBoolean()) otherDeviceId = d.get("deviceId").asText();
        }
        assertThat(delete("/api/v1/me/devices/" + otherDeviceId, token).getStatusCode().value()).isEqualTo(204);
        all.addAll(expectOneAudit("thu hồi thiết bị"));

        UUID customerId = customerId(phone);
        jdbc.sql("update identity.customer set kyc_tier = 1 where id = ?").param(customerId).update();
        String faceId = post("/api/v1/challenges", Map.of("purpose", "CHANGE_PHONE", "factor", "FACE",
                "payload", Map.of("newPhone", newPhone)), token).getBody().get("challengeId").asText();
        jdbc.sql("update identity.otp_challenge set consumed_at = ? where id = ?")
                .params(ts(clock.instant()), UUID.fromString(faceId)).update(); // khuôn mặt đạt (OQ-028)
        String otpId = post("/api/v1/challenges", Map.of("purpose", "CHANGE_PHONE", "factor", "OTP",
                "payload", Map.of("newPhone", newPhone)), token).getBody().get("challengeId").asText();
        all.addAll(newAudits());
        assertThat(post("/api/v1/me/phone", Map.of("newPhone", newPhone, "faceChallengeId", faceId,
                "otpChallengeId", otpId, "otp", otpsTo(newPhone).get(0)), token).getStatusCode().value()).isEqualTo(204);
        all.addAll(expectOneAudit("đổi SĐT"));

        String r1 = session.getBody().get("refreshToken").asText();
        assertThat(refresh(r1).getStatusCode().value()).isEqualTo(200);
        all.addAll(newAudits());
        assertProblem(refresh(r1), 401, "UNAUTHENTICATED");
        all.addAll(expectOneAudit("dùng lại refresh token"));

        List<String> secrets = new ArrayList<>(List.of(PASSWORD, newPassword, changedPassword, "dev-1", "dev-2"));
        secrets.addAll(otpsTo(phone));
        secrets.addAll(otpsTo(newPhone));
        for (JsonNode audit : all) {
            assertThat(audit.hasNonNull("actor")).as("actor: %s", audit).isTrue();
            assertThat(audit.path("action").asText()).as("action: %s", audit).isNotBlank();
            assertThat(audit.path("ip").asText()).as("ip: %s", audit).isEqualTo(ip);
            assertThat(audit.path("traceId").asText()).as("traceId: %s", audit).isNotBlank();
            for (String secret : secrets) assertThat(audit.toString()).doesNotContain(secret);
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("TC-ACC-092: mật khẩu, OTP, token không lọt vào log DEBUG hay event; SĐT đầy đủ chỉ ở data.phone của identity.events")
    void secretsDoNotLeakIntoLogsOrEvents(CapturedOutput output) {
        Set<UUID> before = jdbc.sql("select id from outbox").query(UUID.class).set();
        String phone = newPhone();
        String newPassword = "mat-khau-moi-cho-092";
        JsonNode first = register(phone, "dev-1");
        JsonNode second = loginNewDevice(phone, "dev-2");
        JsonNode rotated = refresh(second.get("refreshToken").asText()).getBody();
        assertProblem(login(phone, "sai-mat-khau-roi", "dev-1"), 401, "INVALID_CREDENTIALS");
        clock.advance(Duration.ofSeconds(31));
        JsonNode forgot = post("/api/v1/auth/password/forgot", Map.of("phone", phone)).getBody();
        assertThat(post("/api/v1/auth/password/reset", Map.of("challengeId", forgot.get("challengeId").asText(),
                "otp", otpsTo(phone).get(0), "newPassword", newPassword)).getStatusCode().value()).isEqualTo(204);

        List<String> secrets = new ArrayList<>(List.of(PASSWORD, newPassword, "sai-mat-khau-roi"));
        for (JsonNode session : List.of(first, second, rotated)) {
            secrets.add(session.get("accessToken").asText());
            secrets.add(session.get("refreshToken").asText());
        }
        secrets.addAll(otpsTo(phone));

        String logs = output.getAll();
        for (String secret : secrets) assertThat(logs).as("log").doesNotContain(secret);
        assertThat(logs).as("log").doesNotContain(e164(phone)).doesNotContain(phone);

        List<String[]> rows = jdbc.sql("select id, topic, payload::text, headers::text from outbox")
                .query((rs, n) -> new String[] { rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4) })
                .list().stream().filter(r -> !before.contains(UUID.fromString(r[0]))).toList();
        assertThat(rows).isNotEmpty();
        for (String[] row : rows) {
            String payload = row[2];
            if (row[1].equals("identity.events")) payload = ((ObjectNode) readTree(payload)).without("phone").toString();
            String event = payload + row[3];
            for (String secret : secrets) assertThat(event).as("event %s", row[1]).doesNotContain(secret);
            assertThat(event).as("event %s", row[1]).doesNotContain(e164(phone)).doesNotContain(phone);
        }
    }

    // ================= helpers =================

    /** Audit mới ghi vào outbox kể từ lần gọi trước (test chạy tuần tự). */
    final Set<UUID> seenAudits = new HashSet<>();

    List<JsonNode> newAudits() {
        return jdbc.sql("select id, payload::text from outbox where topic = 'audit.records'")
                .query((rs, n) -> Map.entry(rs.getObject(1, UUID.class), rs.getString(2))).list().stream()
                .filter(e -> seenAudits.add(e.getKey())).map(e -> readTree(e.getValue())).toList();
    }

    List<JsonNode> expectOneAudit(String operation) {
        List<JsonNode> fresh = newAudits();
        assertThat(fresh).as("audit của thao tác %s", operation).hasSize(1);
        return fresh;
    }

    static Set<String> actions(List<JsonNode> audits) {
        Set<String> actions = new HashSet<>();
        audits.forEach(a -> actions.add(a.path("action").asText()));
        return actions;
    }

    JsonNode readTree(String text) {
        try {
            return json.readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Tổng giá trị của một counter trên /actuator/prometheus (mọi tag). */
    double metric(String name) {
        String body = rest.getForObject("/actuator/prometheus", String.class);
        return body.lines().filter(l -> l.startsWith(name + "_total"))
                .mapToDouble(l -> Double.parseDouble(l.substring(l.lastIndexOf(' ') + 1))).sum();
    }

    String newPhone() {
        return String.format("09%08d", SEQUENCE.incrementAndGet());
    }

    static String e164(String phone) {
        return "+84" + phone.substring(1);
    }

    static OffsetDateTime ts(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    /** Đăng ký hoàn chỉnh; trả phiên. */
    JsonNode register(String phone, String device) {
        ResponseEntity<JsonNode> started = post("/api/v1/auth/register", Map.of("phone", phone));
        assertThat(started.getStatusCode().value()).as("register %s", started.getBody()).isEqualTo(201);
        ResponseEntity<JsonNode> done = post("/api/v1/auth/register/verify",
                registration(started.getBody(), otpsTo(phone).get(0), device));
        assertThat(done.getStatusCode().value()).as("register verify %s", done.getBody()).isEqualTo(201);
        return done.getBody();
    }

    Map<String, Object> registration(JsonNode challenge, String otp, String device) {
        Map<String, Object> body = new HashMap<>();
        body.put("challengeId", challenge.get("challengeId").asText());
        body.put("otp", otp);
        body.put("password", PASSWORD);
        body.put("fullName", "  Nguyễn   Văn A ");
        body.put("termsVersion", TERMS);
        body.put("deviceFingerprint", device);
        return body;
    }

    ResponseEntity<JsonNode> login(String phone, String password, String device) {
        return post("/api/v1/auth/login", Map.of("phone", phone, "password", password, "deviceFingerprint", device));
    }

    /** Đăng nhập từ thiết bị mới qua OTP; trả phiên. */
    JsonNode loginNewDevice(String phone, String device) {
        clock.advance(Duration.ofSeconds(31)); // qua thời gian chờ gửi lại của OTP trước đó
        ResponseEntity<JsonNode> challenged = login(phone, PASSWORD, device);
        assertThat(challenged.getStatusCode().value()).as("login %s", challenged.getBody()).isEqualTo(422);
        ResponseEntity<JsonNode> verified = post("/api/v1/auth/login/verify", Map.of(
                "challengeId", challenged.getBody().get("params").get("challengeId").asText(),
                "otp", otpsTo(phone).get(0), "deviceFingerprint", device));
        assertThat(verified.getStatusCode().value()).isEqualTo(200);
        return verified.getBody();
    }

    ResponseEntity<JsonNode> refresh(String refreshToken) {
        return post("/api/v1/auth/refresh", Map.of("refreshToken", refreshToken));
    }

    ResponseEntity<JsonNode> post(String path, Object body) {
        return post(path, body, null);
    }

    ResponseEntity<JsonNode> post(String path, Object body, String bearer) {
        return exchange(HttpMethod.POST, path, body, bearer);
    }

    ResponseEntity<JsonNode> get(String path, String bearer) {
        return exchange(HttpMethod.GET, path, null, bearer);
    }

    ResponseEntity<JsonNode> delete(String path, String bearer) {
        return exchange(HttpMethod.DELETE, path, null, bearer);
    }

    private ResponseEntity<JsonNode> exchange(HttpMethod method, String path, Object body, String bearer) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Forwarded-For", ip);
        headers.set("User-Agent", "IdentityApiTest");
        if (bearer != null) headers.setBearerAuth(bearer);
        return rest.exchange(path, method, new HttpEntity<>(body, headers), JsonNode.class);
    }

    static void assertProblem(ResponseEntity<JsonNode> response, int status, String code) {
        assertThat(response.getStatusCode().value()).as("body: %s", response.getBody()).isEqualTo(status);
        assertThat(response.getHeaders().getContentType().toString()).startsWith("application/problem+json");
        assertThat(response.getBody().get("code").asText()).isEqualTo(code);
        assertThat(response.getBody().get("status").asInt()).isEqualTo(status);
        assertThat(response.getBody().get("traceId").asText()).isNotBlank();
    }

    /** OTP đã gửi tới một SĐT, mới nhất trước. */
    List<String> otpsTo(String phone) {
        return sender.messagesTo(e164(phone)).stream().filter(m -> m.type().equals("OTP")).map(Message::code).toList();
    }

    List<Message> noticesTo(String phone, String type) {
        return sender.messagesTo(e164(phone)).stream().filter(m -> m.type().equals(type)).toList();
    }

    /** Một mã chắc chắn khác OTP mới nhất của SĐT. */
    String wrongOtp(String phone) {
        return otpsTo(phone).get(0).equals("000000") ? "000001" : "000000";
    }

    UUID customerId(String phone) {
        return jdbc.sql("select id from identity.customer where phone = ?").param(e164(phone)).query(UUID.class).single();
    }

    void setStatus(String phone, String status) {
        jdbc.sql("update identity.customer set status = ? where phone = ?").params(status, e164(phone)).update();
    }

    long count(String sql, Object... params) {
        return jdbc.sql(sql).params(params).query(Long.class).single();
    }

    static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    static JsonNode withoutTraceId(JsonNode problem) {
        return ((com.fasterxml.jackson.databind.node.ObjectNode) problem.deepCopy()).without("traceId");
    }

    @SafeVarargs
    static <T> List<T> inParallel(Callable<T>... calls) throws Exception {
        var pool = Executors.newFixedThreadPool(calls.length);
        try {
            List<T> results = new ArrayList<>();
            for (var future : pool.invokeAll(List.of(calls))) results.add(future.get(60, TimeUnit.SECONDS));
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /** Đợi tới khi có đủ {@code expected} event của một key trên topic; trả theo thứ tự. */
    List<JsonNode> eventsFor(String topic, String key, int expected) throws Exception {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, UUID.randomUUID().toString());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        List<JsonNode> found = new CopyOnWriteArrayList<>();
        try (var consumer = new KafkaConsumer<String, String>(props)) {
            consumer.subscribe(List.of(topic));
            await().atMost(60, TimeUnit.SECONDS).pollInSameThread().until(() -> {
                for (var record : consumer.poll(Duration.ofMillis(200))) {
                    if (key.equals(record.key())) found.add(json.readTree(record.value()));
                }
                return found.size() >= expected;
            });
        }
        assertThat(found).hasSize(expected);
        return found;
    }
}
