import test from "node:test";
import assert from "node:assert/strict";
import { readFile, readdir } from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";
import Ajv2020 from "ajv/dist/2020.js";
import addFormats from "ajv-formats";

const contractDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const fixturesDir = path.join(contractDir, "fixtures");
const schemaPath = path.join(contractDir, "schemas", "v1.schema.json");

const schema = JSON.parse(await readFile(schemaPath, "utf8"));
const ajv = new Ajv2020({ allErrors: true, strict: true });
addFormats(ajv);
ajv.addSchema(schema);

const validators = new Map();
function validatorFor(definition) {
  if (!validators.has(definition)) {
    validators.set(
      definition,
      ajv.compile({ $ref: `${schema.$id}#/$defs/${definition}` })
    );
  }
  return validators.get(definition);
}

function assertValid(value, definition, label) {
  const validate = validatorFor(definition);
  const ok = validate(value);
  assert.equal(
    ok,
    true,
    `${label} 应满足 ${definition}：${JSON.stringify(validate.errors, null, 2)}`
  );
}

function assertInvalid(value, definition, label) {
  const validate = validatorFor(definition);
  const ok = validate(value);
  assert.equal(ok, false, `${label} 不应满足 ${definition}`);
}

async function readFixture(name) {
  return JSON.parse(await readFile(path.join(fixturesDir, name), "utf8"));
}

const fixtureMap = new Map([
  ["health.ready.json", "healthResponse"],
  ["briefing-latest.ready.json", "briefingLatestResponse"],
  ["briefing-latest.manual.json", "briefingLatestResponse"],
  ["briefing-latest.evening.json", "briefingLatestResponse"],
  ["briefing-latest.running.json", "briefingLatestResponse"],
  ["briefing-latest.stale.json", "briefingLatestResponse"],
  ["briefing-latest.empty.json", "briefingLatestResponse"],
  ["briefing-latest.failed-no-snapshot.json", "briefingLatestResponse"],
  ["briefing-latest.running-no-snapshot.json", "briefingLatestResponse"],
  ["briefing-generate.accepted.json", "briefingGenerateAcceptedResponse"],
  ["briefing-job.queued.json", "briefingJobResponse"],
  ["briefing-job.running.json", "briefingJobResponse"],
  ["briefing-job.succeeded.json", "briefingJobResponse"],
  ["briefing-job.failed.json", "briefingJobResponse"],
  ["todos.list.json", "todoListResponse"],
  ["todos.empty.json", "todoListResponse"],
  ["todo.created.json", "todoResponse"],
  ["todo.updated.json", "todoResponse"],
  ["todo.deleted.json", "todoDeleteResponse"],
  ["error.invalid-request.json", "errorResponse"],
  ["error.unauthorized.json", "errorResponse"],
  ["error.forbidden.json", "errorResponse"],
  ["error.not-found.json", "errorResponse"],
  ["error.generation-in-progress.json", "errorResponse"],
  ["error.internal.json", "errorResponse"]
]);

const errorFixtureCodes = new Map([
  ["error.invalid-request.json", "INVALID_REQUEST"],
  ["error.unauthorized.json", "UNAUTHORIZED"],
  ["error.forbidden.json", "FORBIDDEN"],
  ["error.not-found.json", "NOT_FOUND"],
  ["error.generation-in-progress.json", "GENERATION_IN_PROGRESS"],
  ["error.internal.json", "INTERNAL_ERROR"]
]);

// 语义规则：JSON Schema 无法比较两个动态时间字段，由契约测试显式校验。
function latestSemanticErrors(data) {
  const errors = [];
  const { briefing, is_stale, last_attempt } = data;

  if (briefing === null && last_attempt?.status === "succeeded") {
    errors.push("没有成功快照但最近尝试为 succeeded");
  }
  if (briefing !== null && last_attempt === null) {
    errors.push("存在成功快照但缺少 last_attempt");
  }
  if (is_stale) {
    if (briefing === null) {
      errors.push("is_stale=true 但没有成功快照");
    } else if (last_attempt?.status !== "failed") {
      errors.push("is_stale=true 但最近尝试不是 failed");
    } else if (
      !(Date.parse(briefing.generated_at) < Date.parse(last_attempt.finished_at))
    ) {
      errors.push("is_stale=true 但旧快照 generated_at 不早于失败尝试 finished_at");
    }
  }
  if (briefing !== null && last_attempt?.status === "failed") {
    if (!is_stale) errors.push("旧快照 + 最近尝试失败时必须 is_stale=true");
    if (
      Date.parse(briefing.generated_at) >= Date.parse(last_attempt.finished_at)
    ) {
      errors.push("失败尝试 finished_at 必须晚于旧快照 generated_at");
    }
  }
  return errors;
}

function snapshotTimeWindowErrors(briefing) {
  const errors = [];
  if (briefing === null) return errors;

  const generated = Date.parse(briefing.generated_at);
  const start =
    briefing.slot === "evening"
      ? Date.parse(`${briefing.date}T08:00:00+08:00`)
      : generated - 12 * 60 * 60 * 1000;

  for (const item of briefing.news) {
    const published = Date.parse(item.published_at);
    if (published < start || published > generated) {
      errors.push(`${item.title} 的 published_at 超出时间窗`);
    }
  }
  return errors;
}

test("schema 可被 Ajv 2020-12 严格模式加载", () => {
  assert.equal(schema.$id, "https://ai-briefing.local/contract/v1/schema.json");
  assert.equal(schema.$defs.briefingLatestResponse.properties.schema_version.const, 1);
});

test("fixtures 目录中的每个 JSON 都在测试清单内", async () => {
  const files = (await readdir(fixturesDir))
    .filter((name) => name.endsWith(".json"))
    .sort();
  assert.deepEqual(files, [...fixtureMap.keys()].sort());
});

for (const [file, definition] of fixtureMap) {
  test(`fixture ${file} 通过 ${definition} 校验`, async () => {
    const fixture = await readFixture(file);
    assertValid(fixture, definition, file);
  });
}

test("错误 fixture 覆盖 Schema 的全部 errorCode 且 code 对应", async () => {
  assert.deepEqual(
    [...errorFixtureCodes.values()].sort(),
    [...schema.$defs.errorCode.enum].sort()
  );
  for (const [file, code] of errorFixtureCodes) {
    const fixture = await readFixture(file);
    assert.equal(fixture.data, null, `${file} data 应为 null`);
    assert.equal(fixture.error.code, code, `${file} code 不符`);
  }
});

test("全部 latest fixture 满足跨字段语义与内容时间窗", async () => {
  const files = [...fixtureMap.keys()].filter((name) =>
    name.startsWith("briefing-latest.")
  );
  for (const file of files) {
    const { data } = await readFixture(file);
    assert.deepEqual(latestSemanticErrors(data), [], `${file} 语义约束`);
    assert.deepEqual(
      snapshotTimeWindowErrors(data.briefing),
      [],
      `${file} 内容时间窗`
    );
  }
});

test("ready fixture：状态、天气与数据源语义一致", async () => {
  const { data } = await readFixture("briefing-latest.ready.json");
  const { briefing, is_stale, last_attempt } = data;

  assert.equal(is_stale, false);
  assert.equal(briefing.status, "ready");
  assert.equal(briefing.slot, "morning");
  assert.equal(last_attempt.status, "succeeded");
  assert.equal(last_attempt.error, null);
  assert.equal(
    Date.parse(last_attempt.finished_at),
    Date.parse(briefing.generated_at)
  );
  assert.equal(briefing.weather.aqi_status, "ok");
  assert.equal(typeof briefing.weather.aqi, "number");

  const byName = new Map(briefing.sources.map((source) => [source.name, source]));
  assert.equal(byName.get("Hacker News").status, "ok");
  assert.ok(byName.get("Hacker News").items > 0);
  assert.equal(byName.get("少数派").status, "empty");
  assert.equal(byName.get("少数派").items, 0);
  assert.equal(byName.get("TechCrunch AI").status, "error");
  assert.equal(byName.get("TechCrunch AI").error, "timeout");
  assert.equal(byName.get("TechCrunch AI").items, undefined);
});

test("manual fixture：手动简报 slot 为 null，按最近 12 小时取内容", async () => {
  const { data } = await readFixture("briefing-latest.manual.json");
  assert.equal(data.briefing.slot, null);
  assert.equal(data.is_stale, false);
  assert.equal(data.last_attempt.status, "succeeded");
  assert.deepEqual(snapshotTimeWindowErrors(data.briefing), []);
});

test("evening fixture：slot=evening、天气不可用为 null 且内容在 08:00 后", async () => {
  const { data } = await readFixture("briefing-latest.evening.json");
  assert.equal(data.briefing.slot, "evening");
  assert.equal(data.briefing.weather, null);
  assert.equal(data.is_stale, false);
  assert.equal(data.last_attempt.status, "succeeded");
  assert.deepEqual(snapshotTimeWindowErrors(data.briefing), []);
});

test("内容时间窗：边界包含且窗外条目会被检出", async () => {
  const manual = (await readFixture("briefing-latest.manual.json")).data.briefing;
  const morning = (await readFixture("briefing-latest.ready.json")).data.briefing;
  const evening = (await readFixture("briefing-latest.evening.json")).data.briefing;

  function withPublishedAt(snapshot, publishedAt) {
    const clone = structuredClone(snapshot);
    clone.news[0].published_at = publishedAt;
    return clone;
  }

  // 手动刷新：generated_at=2026-12-29T14:30:08+08:00，窗口 [02:30:08, 14:30:08]
  assert.deepEqual(
    snapshotTimeWindowErrors(
      withPublishedAt(manual, "2026-12-29T02:30:08+08:00")
    ),
    []
  );
  assert.deepEqual(
    snapshotTimeWindowErrors(
      withPublishedAt(manual, "2026-12-29T14:30:08+08:00")
    ),
    []
  );
  for (const publishedAt of [
    "2026-12-29T02:30:07+08:00",
    "2026-12-29T14:30:09+08:00"
  ]) {
    assert.notDeepEqual(
      snapshotTimeWindowErrors(withPublishedAt(manual, publishedAt)),
      [],
      `手动刷新应拒绝 ${publishedAt}`
    );
  }

  // 晨报：generated_at=2026-12-29T08:00:31+08:00，窗口 [前一天 20:00:31, 08:00:31]
  assert.deepEqual(
    snapshotTimeWindowErrors(
      withPublishedAt(morning, "2026-12-28T20:00:31+08:00")
    ),
    []
  );
  assert.notDeepEqual(
    snapshotTimeWindowErrors(
      withPublishedAt(morning, "2026-12-28T20:00:30+08:00")
    ),
    []
  );
  assert.notDeepEqual(
    snapshotTimeWindowErrors(
      withPublishedAt(morning, "2026-12-29T08:00:32+08:00")
    ),
    []
  );

  // 晚报：generated_at=2026-12-29T18:00:27+08:00，窗口 [当日 08:00, 18:00:27]
  assert.deepEqual(
    snapshotTimeWindowErrors(
      withPublishedAt(evening, "2026-12-29T08:00:00+08:00")
    ),
    []
  );
  for (const publishedAt of [
    "2026-12-29T07:59:59+08:00",
    "2026-12-29T18:00:28+08:00"
  ]) {
    assert.notDeepEqual(
      snapshotTimeWindowErrors(withPublishedAt(evening, publishedAt)),
      [],
      `晚报应拒绝 ${publishedAt}`
    );
  }
});

test("stale fixture：保留旧 generated_at，失败尝试晚于快照且 AQI 为 null", async () => {
  const { data } = await readFixture("briefing-latest.stale.json");
  const { briefing, last_attempt, is_stale } = data;

  assert.equal(is_stale, true);
  assert.equal(briefing.status, "ready");
  assert.equal(briefing.generated_at, "2026-12-29T08:00:31+08:00");
  assert.equal(last_attempt.status, "failed");
  assert.ok(Date.parse(briefing.generated_at) < Date.parse(last_attempt.finished_at));
  assert.equal(briefing.weather.aqi_status, "unavailable");
  assert.equal(briefing.weather.aqi, null);
  assert.notEqual(briefing.weather.aqi, 0);
  assert.deepEqual(latestSemanticErrors(data), []);

  const reversedOrder = structuredClone(data);
  reversedOrder.last_attempt.finished_at = "2026-12-29T07:59:00+08:00";
  assert.notDeepEqual(
    latestSemanticErrors(reversedOrder),
    [],
    "语义测试应拒绝失败时间早于旧快照的 stale 数据"
  );
});

test("empty fixture：从未尝试时两个字段均为 null", async () => {
  const { data } = await readFixture("briefing-latest.empty.json");
  assert.equal(data.briefing, null);
  assert.equal(data.last_attempt, null);
  assert.equal(data.is_stale, false);
});

test("首次失败 fixture：无快照时由 failed last_attempt 表达失败且 is_stale=false", async () => {
  const { data } = await readFixture("briefing-latest.failed-no-snapshot.json");
  assert.equal(data.briefing, null);
  assert.equal(data.is_stale, false);
  assert.equal(data.last_attempt.status, "failed");
  assert.ok(data.last_attempt.error.length > 0);
});

test("running fixture：已有快照、新尝试运行中时不标 stale", async () => {
  const { data } = await readFixture("briefing-latest.running.json");
  assert.notEqual(data.briefing, null);
  assert.equal(data.is_stale, false);
  assert.equal(data.last_attempt.status, "running");
  assert.equal(data.last_attempt.finished_at, null);
  assert.equal(data.last_attempt.error, null);
});

test("首次运行 fixture：无快照但尝试运行中时由 last_attempt 表达进度", async () => {
  const { data } = await readFixture("briefing-latest.running-no-snapshot.json");
  assert.equal(data.briefing, null);
  assert.equal(data.is_stale, false);
  assert.equal(data.last_attempt.status, "running");
  assert.equal(data.last_attempt.finished_at, null);
});

test("job fixtures：queued/manual 与自动时段约束", async () => {
  const queued = (await readFixture("briefing-job.queued.json")).data;
  const running = (await readFixture("briefing-job.running.json")).data;
  const succeeded = (await readFixture("briefing-job.succeeded.json")).data;
  const failed = (await readFixture("briefing-job.failed.json")).data;

  for (const job of [queued, running]) {
    assert.equal(job.trigger, "manual");
    assert.equal(job.slot, null);
    assert.equal(job.finished_at, null);
    assert.equal(job.error, null);
  }

  assert.equal(succeeded.trigger, "schedule");
  assert.equal(succeeded.slot, "evening");
  assert.equal(succeeded.error, null);

  assert.equal(failed.trigger, "catchup");
  assert.equal(failed.slot, "evening");
  assert.equal(failed.status, "failed");
  assert.ok(failed.error.length > 0);
});

test("响应 envelope：schema_version 必须为 1，成功与错误互斥", async () => {
  const ready = await readFixture("briefing-latest.ready.json");
  assertInvalid({ ...structuredClone(ready), schema_version: 2 }, "briefingLatestResponse", "schema_version=2");
  const noVersion = structuredClone(ready);
  delete noVersion.schema_version;
  assertInvalid(noVersion, "briefingLatestResponse", "缺少 schema_version");
  assertInvalid(
    { ...structuredClone(ready), error: { code: "INVALID_REQUEST", message: "x" } },
    "briefingLatestResponse",
    "成功响应同时携带 error"
  );
});

test("briefing 字段与时间规则拒绝非法值", async () => {
  const ready = await readFixture("briefing-latest.ready.json");
  const failedStatus = structuredClone(ready);
  failedStatus.data.briefing.status = "failed";
  assertInvalid(failedStatus, "briefingLatestResponse", "latest 快照 status=failed");

  const utcTimestamp = structuredClone(ready);
  utcTimestamp.data.briefing.generated_at = "2026-12-29T00:00:31Z";
  assertInvalid(utcTimestamp, "briefingLatestResponse", "时间戳使用 Z 而不是 +08:00");

  const badSlot = structuredClone(ready);
  badSlot.data.briefing.slot = "manual";
  assertInvalid(badSlot, "briefingLatestResponse", "slot=manual");

  const unknownField = structuredClone(ready);
  unknownField.data.briefing.extra = true;
  assertInvalid(unknownField, "briefingLatestResponse", "快照包含未知字段");
});

test("天气与数据源异常值被拒绝", async () => {
  const ready = await readFixture("briefing-latest.ready.json");

  const aqiZeroUnavailable = structuredClone(ready);
  aqiZeroUnavailable.data.briefing.weather.aqi_status = "unavailable";
  aqiZeroUnavailable.data.briefing.weather.aqi = 0;
  assertInvalid(aqiZeroUnavailable, "briefingLatestResponse", "AQI 不可用却显示 0");

  const aqiMissing = structuredClone(ready);
  aqiMissing.data.briefing.weather.aqi_status = "ok";
  aqiMissing.data.briefing.weather.aqi = null;
  assertInvalid(aqiMissing, "briefingLatestResponse", "AQI 状态 ok 但值为 null");

  const unavailableWithLastUpdate = structuredClone(ready);
  unavailableWithLastUpdate.data.briefing.weather.aqi_status = "unavailable";
  unavailableWithLastUpdate.data.briefing.weather.aqi = null;
  assertValid(
    unavailableWithLastUpdate,
    "briefingLatestResponse",
    "AQI 不可用但保留上次更新时间"
  );

  const precipTooHigh = structuredClone(ready);
  precipTooHigh.data.briefing.weather.precip = 101;
  assertInvalid(precipTooHigh, "briefingLatestResponse", "降水概率超过 100");

  const negativeAqi = structuredClone(ready);
  negativeAqi.data.briefing.weather.aqi = -1;
  assertInvalid(negativeAqi, "briefingLatestResponse", "AQI 为负数");

  const unsafeUrl = structuredClone(ready);
  unsafeUrl.data.briefing.news[0].url = "javascript:alert(1)";
  assertInvalid(unsafeUrl, "briefingLatestResponse", "新闻 URL 使用 javascript 协议");

  const errorWithoutReason = structuredClone(ready);
  errorWithoutReason.data.briefing.sources[3].error = "";
  assertInvalid(errorWithoutReason, "briefingLatestResponse", "error 源缺少错误原因");

  const okWithZero = structuredClone(ready);
  okWithZero.data.briefing.sources[0].items = 0;
  assertInvalid(okWithZero, "briefingLatestResponse", "ok 源 items=0");

  const emptyWithError = structuredClone(ready);
  emptyWithError.data.briefing.sources[2].error = "oops";
  assertInvalid(emptyWithError, "briefingLatestResponse", "empty 源携带错误");
});

test("新闻 URL 只接受规范化的小写 DNS 主机名 http/https 地址", async () => {
  const ready = await readFixture("briefing-latest.ready.json");

  for (const url of [
    "https://",
    "https://??.??/a",
    "HTTPS://example.com/a",
    "https://EXAMPLE.COM/a",
    "https://Example.com/a",
    "ftp://example.com/a",
    "//example.com/a",
    "https://example.com:0/a",
    "https://example.com:65536/a",
    "https://example.com:99999/a",
    "https://[2001:db8::1]/a",
    "https://user:pass@example.com/a",
    "https://example.com./a"
  ]) {
    const mutated = structuredClone(ready);
    mutated.data.briefing.news[0].url = url;
    assertInvalid(mutated, "briefingLatestResponse", `URL ${url}`);
  }

  for (const url of [
    "https://example.com",
    "https://example.com/a?b=1#c",
    "https://example.com:1/a",
    "https://example.com:65535/a",
    "https://sub.example.co.uk:8443/a",
    "https://xn--fiqs8s/"
  ]) {
    const valid = structuredClone(ready);
    valid.data.briefing.news[0].url = url;
    assertValid(valid, "briefingLatestResponse", `合法 URL ${url}`);
  }
});

test("latest 的状态组合约束：禁止不可能的快照/尝试组合", async () => {
  const ready = await readFixture("briefing-latest.ready.json");
  const staleWithSuccessfulAttempt = structuredClone(ready);
  staleWithSuccessfulAttempt.data.is_stale = true;
  assertInvalid(staleWithSuccessfulAttempt, "briefingLatestResponse", "is_stale=true 但最近尝试成功");

  const staleFromStaleFixture = await readFixture("briefing-latest.stale.json");
  const failedWithoutMessage = structuredClone(staleFromStaleFixture);
  failedWithoutMessage.data.last_attempt.error = null;
  assertInvalid(failedWithoutMessage, "briefingLatestResponse", "失败尝试缺少 error");

  const failureWithoutStale = structuredClone(staleFromStaleFixture);
  failureWithoutStale.data.is_stale = false;
  assertInvalid(failureWithoutStale, "briefingLatestResponse", "有快照且最近尝试失败却 is_stale=false");

  const noSnapshotStale = structuredClone(await readFixture("briefing-latest.empty.json"));
  noSnapshotStale.data.is_stale = true;
  assertInvalid(noSnapshotStale, "briefingLatestResponse", "无快照却 is_stale=true");

  const noSnapshotWithSuccess = structuredClone(await readFixture("briefing-latest.failed-no-snapshot.json"));
  noSnapshotWithSuccess.data.last_attempt = {
    status: "succeeded",
    finished_at: "2026-12-29T08:05:02+08:00",
    error: null
  };
  assertInvalid(
    noSnapshotWithSuccess,
    "briefingLatestResponse",
    "briefing=null 但 last_attempt=succeeded"
  );

  const snapshotWithoutAttempt = structuredClone(ready);
  snapshotWithoutAttempt.data.last_attempt = null;
  assertInvalid(
    snapshotWithoutAttempt,
    "briefingLatestResponse",
    "存在成功快照但 last_attempt=null"
  );

  const runningWithFinishedAt = structuredClone(await readFixture("briefing-latest.running.json"));
  runningWithFinishedAt.data.last_attempt.finished_at = "2026-12-29T14:31:00+08:00";
  assertInvalid(
    runningWithFinishedAt,
    "briefingLatestResponse",
    "last_attempt=running 但已有 finished_at"
  );

  const succeededWithoutFinishedAt = structuredClone(ready);
  succeededWithoutFinishedAt.data.last_attempt.finished_at = null;
  assertInvalid(
    succeededWithoutFinishedAt,
    "briefingLatestResponse",
    "last_attempt=succeeded 但缺少 finished_at"
  );
});

test("job 状态与 trigger/slot 约束被拒绝", async () => {
  const running = await readFixture("briefing-job.running.json");

  const manualWithSlot = structuredClone(running);
  manualWithSlot.data.slot = "morning";
  assertInvalid(manualWithSlot, "briefingJobResponse", "manual 任务带 morning slot");

  const autoWithoutSlot = structuredClone(running);
  autoWithoutSlot.data.trigger = "schedule";
  autoWithoutSlot.data.slot = null;
  assertInvalid(autoWithoutSlot, "briefingJobResponse", "schedule 任务 slot=null");

  const runningWithFinish = structuredClone(running);
  runningWithFinish.data.finished_at = "2026-12-29T14:31:00+08:00";
  assertInvalid(runningWithFinish, "briefingJobResponse", "running 任务已有 finished_at");

  const queuedWithError = structuredClone(await readFixture("briefing-job.queued.json"));
  queuedWithError.data.error = "boom";
  assertInvalid(queuedWithError, "briefingJobResponse", "queued 任务已有 error");

  const failedWithoutError = structuredClone(await readFixture("briefing-job.failed.json"));
  failedWithoutError.data.error = null;
  assertInvalid(failedWithoutError, "briefingJobResponse", "failed 任务缺少 error");
});

test("生成请求与待办请求契约：字段、日期与文本校验", () => {
  assertValid({}, "emptyRequest", "手动生成使用空对象请求体");
  assertInvalid({ force: true }, "emptyRequest", "手动生成携带未知字段");

  assertValid({ text: "写周报" }, "todoCreateRequest", "创建待办（省略 due_date）");
  assertValid({ text: "写周报", due_date: null }, "todoCreateRequest", "创建待办（due_date=null）");
  assertValid({ text: "写周报", due_date: "2026-12-30" }, "todoCreateRequest", "创建待办（带日期）");
  assertValid({ done: true }, "todoPatchRequest", "PATCH 只更新 done");
  assertValid({ due_date: null }, "todoPatchRequest", "PATCH 清空 due_date");
  assertValid({ text: "  改写后的文本  " }, "todoPatchRequest", "PATCH 更新文本");

  assertInvalid({ text: "   " }, "todoCreateRequest", "空白文本");
  assertInvalid({ text: "写周报", done: true }, "todoCreateRequest", "创建时传 done");
  assertInvalid({}, "todoPatchRequest", "PATCH 空对象");
  assertInvalid({ due_date: "2026-12-30T08:00:00+08:00" }, "todoPatchRequest", "due_date 使用时间戳");
  assertInvalid({ due_date: "2026/12/30" }, "todoPatchRequest", "due_date 格式错误");
  assertInvalid({ done: "yes" }, "todoPatchRequest", "done 不是布尔值");
});

test("错误 envelope 拒绝数据字段和未知错误码", async () => {
  const error = await readFixture("error.invalid-request.json");
  const withData = structuredClone(error);
  withData.data = {};
  assertInvalid(withData, "errorResponse", "错误响应同时携带 data");

  const unknownCode = structuredClone(error);
  unknownCode.error.code = "SOMETHING_ELSE";
  assertInvalid(unknownCode, "errorResponse", "未知错误码");

  const emptyMessage = structuredClone(error);
  emptyMessage.error.message = " ";
  assertInvalid(emptyMessage, "errorResponse", "空白错误消息");
});
