/**
 * BFF xử lý kết quả `auth/refresh` theo mã HTTP: chỉ 401 là hết phiên (xoá cookie); 5xx là lỗi hạ tầng (502, giữ phiên);
 * 4xx khác (ví dụ 429) trả nguyên cho trình duyệt, giữ phiên.
 */
export function refreshOutcome(status: number): "session" | "expired" | "relay" | "error" {
  if (status >= 200 && status < 300) return "session";
  if (status === 401) return "expired";
  return status >= 500 ? "error" : "relay";
}
