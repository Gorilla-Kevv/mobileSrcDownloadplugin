const test = require("node:test");
const assert = require("node:assert/strict");
const {
  sanitizePhoneUrl,
  generateChallenge,
  buildChallengePayload,
  parsePairPayload,
  connectionErrorForStatus,
  requirePairedStatus
} = require("../extension/shared/pairing.js");

test("手机可达但 PIN 错误时不得报告连接成功", () => {
  const status = { deviceName: "Pixel", appVersion: "1.1.37", paired: false };
  assert.throws(
    () => requirePairedStatus(status),
    /PIN/
  );
  assert.deepEqual(
    requirePairedStatus({ ...status, paired: true }),
    { ...status, paired: true }
  );
});

test("未配置手机地址时保持未配置，不请求固定 IP", () => {
  assert.equal(sanitizePhoneUrl(""), "");
  assert.equal(sanitizePhoneUrl(null), "");
  assert.equal(sanitizePhoneUrl("  "), "");
});

test("Option B 挑战令牌与二维码载荷格式正确", () => {
  const c1 = generateChallenge();
  const c2 = generateChallenge();
  assert.match(c1, /^[0-9a-f]{16}$/);
  assert.match(c2, /^[0-9a-f]{16}$/);
  assert.notEqual(c1, c2);

  const payload = buildChallengePayload(c1);
  assert.equal(payload, `clipdown://pair?challenge=${c1}&v=2`);
  assert.throws(() => buildChallengePayload("short"), /令牌/);
});

test("电脑生成的配对码解析出手机地址和完整 PIN", () => {
  const pair = parsePairPayload(
    "clipdown://pair?url=http%3A%2F%2F192.168.31.8%3A8765&pin=012345"
  );
  assert.deepEqual(pair, { url: "http://192.168.31.8:8765", pin: "012345" });
});

test("拒绝缺少 PIN 或非 HTTP 地址的配对码", () => {
  assert.equal(parsePairPayload("clipdown://pair?url=http%3A%2F%2F192.168.1.8%3A8765"), null);
  assert.equal(parsePairPayload("clipdown://pair?url=ftp%3A%2F%2F192.168.1.8%3A8765&pin=123456"), null);
});

test("兼容手机复制的手动连接信息（含自定义端口、前导零与 JSON 格式）", () => {
  const pair = parsePairPayload("手机连接电脑\n地址：http://10.0.0.8:9999\nPIN：012345");
  assert.deepEqual(pair, { url: "http://10.0.0.8:9999", pin: "012345" });

  const jsonPair = parsePairPayload(JSON.stringify({ ip: "192.168.50.9", port: 9123, pin: "004321" }));
  assert.deepEqual(jsonPair, { url: "http://192.168.50.9:9123", pin: "004321" });
});

test("PIN 错误、429 锁定与手机离线返回不同恢复指引", () => {
  assert.match(connectionErrorForStatus(401), /PIN/);
  assert.match(connectionErrorForStatus(403), /PIN/);
  assert.match(connectionErrorForStatus(429), /锁定|频繁|过多/);
  assert.doesNotMatch(connectionErrorForStatus(404), /PIN.*错误/);
});
