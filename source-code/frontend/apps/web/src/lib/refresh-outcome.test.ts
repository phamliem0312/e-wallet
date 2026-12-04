import assert from "node:assert/strict";
import { test } from "node:test";
import { refreshOutcome } from "./refresh-outcome.ts";

test("chỉ 401 là hết phiên", () => {
  assert.equal(refreshOutcome(200), "session");
  assert.equal(refreshOutcome(401), "expired");
});

test("429 và 4xx khác trả lại trình duyệt, không xoá phiên", () => {
  for (const status of [400, 403, 404, 409, 422, 429]) assert.equal(refreshOutcome(status), "relay", String(status));
});

test("5xx là lỗi hạ tầng", () => {
  for (const status of [500, 502, 503, 504]) assert.equal(refreshOutcome(status), "error", String(status));
});
