# web — BFF Next.js cho khách hàng

Trình duyệt chỉ gọi `/api/*` của web; `src/app/api/[...path]/route.ts` chuyển tiếp tới api-gateway và giữ token trong
cookie httpOnly.

```bash
npm ci
npm run dev     # http://localhost:3000, cần gateway ở GATEWAY_URL (mặc định http://localhost:8080)
npm test        # node --test cho logic thuần trong src/lib (Node 22, type stripping, không cần dependency)
npm run lint
npm run build
```

## Biến môi trường

| Biến | Mặc định | Ý nghĩa |
|---|---|---|
| `GATEWAY_URL` | `http://localhost:8080` | Địa chỉ api-gateway |
| `COOKIE_SECURE` | `true` khi `NODE_ENV=production` | Cờ `Secure` của cookie |
| `TRUSTED_PROXY_HOPS` | `1` | Số proxy tin cậy đứng trước web, mỗi proxy nối thêm một IP vào `X-Forwarded-For` |

## X-Forwarded-For (giả định topology)

[Giả định] Trước web có đúng một load balancer tin cậy (`TRUSTED_PROXY_HOPS=1`); LB **nối thêm** IP của bên kết nối tới
nó vào cuối `X-Forwarded-For` và web không nhận kết nối trực tiếp từ Internet. Gateway lấy phần tử ngoài cùng bên phải
của XFF làm khoá rate limit, nên BFF không chép header của client mà:

- lấy phần tử thứ `TRUSTED_PROXY_HOPS` tính từ phải (các phần tử bên trái do client tự đặt);
- **ghi đè** XFF gửi gateway bằng đúng giá trị đó nếu là địa chỉ IP hợp lệ;
- không đủ phần tử, không hợp lệ, hoặc `TRUSTED_PROXY_HOPS=0` thì không gửi XFF (gateway thấy IP của web).

Có thêm CDN/WAF nối IP trước LB thì tăng `TRUSTED_PROXY_HOPS` cho bằng số lớp. Chạy local không có LB: Next.js tự đặt
XFF bằng IP socket khi request không có header, nên mặc định `1` vẫn đúng (script `scripts/e2e-m1.mjs` gửi một IP giả
lập như LB). Đặt sai số lớp thì hoặc client giả được IP (đặt thiếu), hoặc mọi khách chung một khoá rate limit (đặt thừa).

## Làm mới phiên

Các request đồng thời cùng refresh token trong một process được gom thành một lần gọi `auth/refresh`; trang gọi nhiều
API cần phiên thì gọi tuần tự. Nhiều instance web hoặc nhiều tab vẫn có thể mất phiên (OQ-037).
