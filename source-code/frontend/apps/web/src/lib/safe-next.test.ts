import assert from "node:assert/strict";
import { test } from "node:test";
import { safeNext } from "./safe-next.ts";

const ORIGIN = "https://vi.example";

test("giữ đường dẫn nội bộ kèm query", () => {
  assert.equal(safeNext("/account/security", ORIGIN), "/account/security");
  assert.equal(safeNext("/account?tab=1", ORIGIN), "/account?tab=1");
  assert.equal(safeNext(`${ORIGIN}/account/password`, ORIGIN), "/account/password");
});

test("thiếu hoặc rỗng thì về /account", () => {
  assert.equal(safeNext(null, ORIGIN), "/account");
  assert.equal(safeNext("", ORIGIN), "/account");
});

test("chặn chuyển sang origin khác", () => {
  for (const next of [
    "//evil.example",
    "/\\evil.example", // ?next=/%5Cevil.example sau khi giải mã
    "\\\\evil.example",
    "/\t/evil.example", // ?next=/%09/evil.example
    "/\n/evil.example",
    "https://evil.example/account",
    "http://vi.example/account", // khác scheme là khác origin
    "javascript:alert(1)",
    "data:text/html,x",
    "/.//evil.example", // chuẩn hoá thành //evil.example
    "/a/..//evil.example",
    "https://vi.example@evil.example/",
  ]) {
    assert.equal(safeNext(next, ORIGIN), "/account", JSON.stringify(next));
  }
});

test("bỏ fragment, không bao giờ trả protocol-relative", () => {
  assert.equal(safeNext("/account#x", ORIGIN), "/account");
  assert.equal(safeNext("/%2F/evil.example", ORIGIN), "/%2F/evil.example");
});
