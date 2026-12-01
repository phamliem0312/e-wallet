import assert from "node:assert/strict";
import { test } from "node:test";
import { singleFlight } from "./single-flight.ts";

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (error: unknown) => void;
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej; });
  return { promise, resolve, reject };
}

test("các lần gọi đồng thời cùng key dùng chung một lời gọi và cùng kết quả", async () => {
  const gate = deferred<string>();
  let calls = 0;
  const fn = () => { calls++; return gate.promise; };
  const a = singleFlight("k1", fn);
  const b = singleFlight("k1", fn);
  gate.resolve("session-moi");
  assert.deepEqual(await Promise.all([a, b]), ["session-moi", "session-moi"]);
  assert.equal(calls, 1);
});

test("key khác chạy riêng", async () => {
  let calls = 0;
  const fn = async () => ++calls;
  await Promise.all([singleFlight("k2", fn), singleFlight("k3", fn)]);
  assert.equal(calls, 2);
});

test("xong là bỏ khỏi map: lần gọi sau chạy lại, không cache", async () => {
  let calls = 0;
  const fn = async () => ++calls;
  assert.equal(await singleFlight("k4", fn), 1);
  assert.equal(await singleFlight("k4", fn), 2);
});

test("lỗi truyền tới mọi người đợi và cũng bỏ khỏi map", async () => {
  const gate = deferred<string>();
  let calls = 0;
  const failing = () => { calls++; return gate.promise; };
  const a = singleFlight("k5", failing);
  const b = singleFlight("k5", failing);
  gate.reject(new Error("gateway chết"));
  await assert.rejects(a, /gateway chết/);
  await assert.rejects(b, /gateway chết/);
  assert.equal(await singleFlight("k5", async () => "ok"), "ok");
  assert.equal(calls, 1);
});
