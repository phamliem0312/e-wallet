import { isIP } from "node:net";

/** Số proxy tin cậy đứng trước web (TRUSTED_PROXY_HOPS), mặc định 1 = một load balancer nối thêm IP khách. */
export function trustedHops(raw: string | undefined): number {
  if (raw === undefined || raw === "") return 1;
  const hops = Number(raw);
  if (!Number.isInteger(hops) || hops < 0) throw new Error(`TRUSTED_PROXY_HOPS không hợp lệ: ${raw}`);
  return hops;
}

/**
 * IP khách từ X-Forwarded-For: phần tử thứ `hops` tính từ phải (các phần tử bên trái do client tự đặt, không tin).
 * Thiếu phần tử, không phải địa chỉ IP, hoặc hops = 0 thì undefined (BFF không gửi header).
 */
export function clientIp(forwardedFor: string | null, hops: number): string | undefined {
  if (!forwardedFor || hops < 1) return undefined;
  const parts = forwardedFor.split(",").map((part) => part.trim());
  const ip = parts[parts.length - hops];
  return ip && isIP(ip) ? ip : undefined;
}
