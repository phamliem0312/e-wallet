/**
 * Đích chuyển tiếp sau đăng nhập (?next=), chống open redirect: parse theo WHATWG như trình duyệt (gỡ tab/xuống dòng,
 * coi "\" là "/") rồi chỉ nhận cùng origin. Trả pathname+search; bỏ đường dẫn bắt đầu "//" vì router sẽ hiểu là
 * protocol-relative (ví dụ "/.//evil.example" chuẩn hoá thành "//evil.example").
 */
export function safeNext(next: string | null, origin: string): string {
  if (!next) return "/account";
  try {
    const url = new URL(next, origin);
    const path = url.pathname + url.search;
    return url.origin === origin && !path.startsWith("//") ? path : "/account";
  } catch {
    return "/account";
  }
}
