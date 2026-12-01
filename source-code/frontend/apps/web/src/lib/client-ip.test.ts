import assert from "node:assert/strict";
import { test } from "node:test";
import { clientIp, trustedHops } from "./client-ip.ts";

test("TRUSTED_PROXY_HOPS: mặc định 1, số nguyên không âm, sai thì báo lỗi", () => {
  assert.equal(trustedHops(undefined), 1);
  assert.equal(trustedHops(""), 1);
  assert.equal(trustedHops("0"), 0);
  assert.equal(trustedHops("2"), 2);
  for (const raw of ["-1", "1.5", "abc"]) assert.throws(() => trustedHops(raw), raw);
});

test("hops=1 lấy phần tử ngoài cùng bên phải, bỏ phần client tự đặt", () => {
  assert.equal(clientIp("203.0.113.7", 1), "203.0.113.7");
  assert.equal(clientIp("1.1.1.1, 2.2.2.2,203.0.113.7", 1), "203.0.113.7");
  assert.equal(clientIp("1.1.1.1, 2001:db8::1", 1), "2001:db8::1");
});

test("hops=N lấy phần tử thứ N tính từ phải", () => {
  assert.equal(clientIp("9.9.9.9, 203.0.113.7, 10.0.0.2", 2), "203.0.113.7");
});

test("không đủ phần tử, không hợp lệ, hoặc hops=0 thì không có IP", () => {
  assert.equal(clientIp(null, 1), undefined);
  assert.equal(clientIp("", 1), undefined);
  assert.equal(clientIp("203.0.113.7", 2), undefined);
  assert.equal(clientIp("203.0.113.7", 0), undefined);
  assert.equal(clientIp("1.1.1.1, evil", 1), undefined);
  assert.equal(clientIp("1.1.1.1, 203.0.113.7:4444", 1), undefined);
  assert.equal(clientIp("1.1.1.1, 203.0.113.7\r\nx-evil: 1", 1), undefined);
  assert.equal(clientIp("1.1.1.1,", 1), undefined);
});
