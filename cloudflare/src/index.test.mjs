import test from "node:test";
import assert from "node:assert/strict";
import worker, { roomRoute, AiBudget } from "./index.mjs";

test("allows existing room protocol and rejects arbitrary proxy paths", () => {
  assert.equal(roomRoute("POST", "/api/parties"), true);
  assert.equal(roomRoute("GET", "/ws/parties/ABC123"), true);
  assert.equal(roomRoute("POST", "/api/parties/ABC123/join"), true);
  assert.equal(roomRoute("POST", "/api/parties/ABC123/leave"), true);
  assert.equal(roomRoute("GET", "/api/parties/ABC123/preview"), true);
  assert.equal(roomRoute("GET", "/api/admin"), false);
  assert.equal(roomRoute("POST", "/ws/parties/ABC123"), false);
});
test("unconfigured AI fails closed", async () => {
  const r = await worker.fetch(new Request("https://example.com/v1/music-query", { method: "POST", body: "{}" }), {});
  assert.equal(r.status, 503);
});
test("quota rejects third request in a minute", async () => {
  const data = new Map();
  const storage = { transaction: fn => fn({ get: k => data.get(k), put: (k, v) => data.set(k, v) }) };
  const budget = new AiBudget({ storage }, { AI_DAILY_LIMIT: "10" });
  assert.equal((await budget.fetch()).status, 200);
  assert.equal((await budget.fetch()).status, 200);
  assert.equal((await budget.fetch()).status, 429);
});
