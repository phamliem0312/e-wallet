const inflight = new Map<string, Promise<unknown>>();

/**
 * Các lần gọi cùng `key` khi lần trước chưa xong dùng chung một lời gọi `fn`; xong (kể cả lỗi) là bỏ khỏi map,
 * không cache kết quả. Chỉ trong một process Node.
 */
export function singleFlight<T>(key: string, fn: () => Promise<T>): Promise<T> {
  const running = inflight.get(key) as Promise<T> | undefined;
  if (running) return running;
  const call = fn().finally(() => inflight.delete(key));
  inflight.set(key, call);
  return call;
}
