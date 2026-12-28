import assert from "node:assert/strict";
import { after, describe, it } from "node:test";
import { createServer, request, type IncomingMessage, type Server, type ServerResponse } from "node:http";
import { createSidecarServer } from "../server.js";
import type { AgentEvent, AgentMessage } from "@earendil-works/pi-agent-core";
import type { AgentFactory, AgentFactoryInput, AgentLike } from "../run.js";
import {
  FALLBACK_MAX_TOKENS,
  MAX_CONTEXT_CHARS,
  MAX_PROXY_AGENTS,
  PRUNE_KEEP_TAIL,
  buildPiAgent,
  catalogModelFor,
  getProxyAgent,
  pruneMessages,
  resolveModelDefinition,
} from "../run.js";
import { callRemoteTool, buildAgentTools } from "../tools.js";

/** Minimal scripted agent: replays canned events, then returns. */
class FakeAgent implements AgentLike {
  readonly state: { errorMessage?: string } = {};
  private listeners: Array<(event: AgentEvent, signal: AbortSignal) => void | Promise<void>> = [];
  private aborted = false;
  private readonly events: AgentEvent[];

  constructor(events: AgentEvent[]) {
    this.events = events;
  }

  subscribe(listener: (event: AgentEvent, signal: AbortSignal) => void | Promise<void>): () => void {
    this.listeners.push(listener);
    return () => {
      this.listeners = this.listeners.filter((l) => l !== listener);
    };
  }

  private async emit(event: AgentEvent): Promise<void> {
    for (const listener of this.listeners) {
      await listener(event, new AbortController().signal);
    }
  }

  async continue(): Promise<void> {
    for (const event of this.events) {
      if (this.aborted) return;
      await this.emit(event);
    }
  }

  abort(): void {
    this.aborted = true;
  }
}

function scriptedFactory(events: AgentEvent[]): (input: AgentFactoryInput) => AgentLike {
  return (_input: AgentFactoryInput) => new FakeAgent(events);
}

function validBody(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    runId: "run-1",
    provider: "zhipu",
    baseUrl: "https://open.bigmodel.cn/api/paas/v4",
    apiKey: "sk-test",
    model: "glm-5.3",
    systemPrompt: "You are helpful.",
    messages: [{ role: "user", content: "hi", timestamp: 1 }],
    tools: [],
    ...overrides,
  };
}

interface HttpResponse {
  status: number | undefined;
  body: string;
  headers: IncomingMessage["headers"];
}

function post(server: Server, path: string, body: unknown, headers: Record<string, string> = {}): Promise<HttpResponse> {
  const address = server.address();
  if (address === null || typeof address === "string") {
    return Promise.reject(new Error("server not listening on a port"));
  }
  const { promise, resolve, reject } = Promise.withResolvers<HttpResponse>();
  const req = request(
    { host: "127.0.0.1", port: address.port, path, method: "POST", headers, agent: false },
    (res: IncomingMessage) => {
      const chunks: Buffer[] = [];
      res.on("data", (c: Buffer) => chunks.push(c));
      res.on("end", () =>
        resolve({
          status: res.statusCode,
          body: Buffer.concat(chunks).toString("utf8"),
          headers: res.headers,
        }),
      );
    },
  );
  req.on("error", reject);
  req.end(typeof body === "string" ? body : JSON.stringify(body));
  return promise;
}

function listen(server: Server): Promise<number> {
  const { promise, resolve } = Promise.withResolvers<number>();
  server.listen(0, "127.0.0.1", () => {
    const address = server.address();
    if (address === null || typeof address === "string") throw new Error("no port");
    resolve(address.port);
  });
  return promise;
}

function portOf(server: Server): number {
  const address = server.address();
  if (address === null || typeof address === "string") throw new Error("server not listening on a port");
  return address.port;
}

function parseSseFrames(raw: string): Array<{ event: string; data: unknown }> {
  const frames: Array<{ event: string; data: unknown }> = [];
  for (const block of raw.split("\n\n")) {
    const lines = block.split("\n").filter((l) => l.length > 0);
    if (lines.length === 0) continue;
    if (lines.every((l) => l.startsWith(":"))) continue; // heartbeat comment
    const event = lines.find((l) => l.startsWith("event: "))?.slice("event: ".length) ?? "";
    const dataLine = lines.find((l) => l.startsWith("data: "))?.slice("data: ".length);
    frames.push({ event, data: dataLine === undefined ? undefined : JSON.parse(dataLine) });
  }
  return frames;
}

function stubToolServer(handler: (body: Record<string, unknown>, res: ServerResponse) => void): Promise<Server> {
  const stub = createServer((req, res) => {
    const chunks: Buffer[] = [];
    req.on("data", (c: Buffer) => chunks.push(c));
    req.on("end", () => {
      handler(JSON.parse(Buffer.concat(chunks).toString("utf8")), res);
    });
  });
  return new Promise((resolve) => {
    stub.listen(0, "127.0.0.1", () => resolve(stub));
  });
}

/* ------------------------------------------------------------------ */

const TEST_TOKEN = "test-sidecar-token";
const AUTH_HEADERS = { "Content-Type": "application/json", "X-Sidecar-Token": TEST_TOKEN };

describe("POST /v1/runs auth", () => {
  it("returns 401 JSON when X-Sidecar-Token mismatches SIDECAR_TOKEN", async () => {
    const server = createSidecarServer({ token: "secret" });
    await listen(server);
    const res = await post(server, "/v1/runs", validBody(), {
      "Content-Type": "application/json",
      "X-Sidecar-Token": "wrong",
    });
    assert.equal(res.status, 401);
    const parsed = JSON.parse(res.body) as { error: { code: string } };
    assert.equal(parsed.error.code, "unauthorized");
    server.close();
  });

  it("returns 401 when the header is absent", async () => {
    const server = createSidecarServer({ token: "secret" });
    await listen(server);
    const res = await post(server, "/v1/runs", validBody(), { "Content-Type": "application/json" });
    assert.equal(res.status, 401);
    server.close();
  });

  it("fails closed with 401 when SIDECAR_TOKEN is unset or blank", async () => {
    const prev = process.env.SIDECAR_TOKEN;
    delete process.env.SIDECAR_TOKEN;
    try {
      const serverUnset = createSidecarServer({
        createAgent: scriptedFactory([{ type: "agent_end", messages: [] }]),
      });
      await listen(serverUnset);
      const resUnset = await post(serverUnset, "/v1/runs", validBody(), {
        "Content-Type": "application/json",
        "X-Sidecar-Token": "anything",
      });
      assert.equal(resUnset.status, 401);
      serverUnset.close();

      const serverBlank = createSidecarServer({
        token: "   ",
        createAgent: scriptedFactory([{ type: "agent_end", messages: [] }]),
      });
      await listen(serverBlank);
      const resBlank = await post(serverBlank, "/v1/runs", validBody(), {
        "Content-Type": "application/json",
        "X-Sidecar-Token": "   ",
      });
      assert.equal(resBlank.status, 401);
      serverBlank.close();
    } finally {
      if (prev !== undefined) process.env.SIDECAR_TOKEN = prev;
    }
  });
});

describe("POST /v1/runs validation", () => {
  const cases: Array<[string, Record<string, unknown>]> = [
    ["missing runId", { runId: undefined }],
    ["missing provider", { provider: undefined }],
    ["missing apiKey", { apiKey: undefined }],
    ["missing model", { model: undefined }],
    ["missing systemPrompt", { systemPrompt: undefined }],
    ["messages not array", { messages: "nope" }],
    ["messages too long", { messages: Array.from({ length: 201 }, () => ({ role: "user", content: "x" })) }],
    ["tools not array", { tools: {} }],
  ];

  for (const [name, override] of cases) {
    it(`400 on ${name}`, async () => {
      const server = createSidecarServer({ token: TEST_TOKEN });
      await listen(server);
      const res = await post(server, "/v1/runs", validBody(override), AUTH_HEADERS);
      assert.equal(res.status, 400);
      const parsed = JSON.parse(res.body) as { error: { code: string; message: string } };
      assert.equal(parsed.error.code, "invalid_request");
      assert.equal(typeof parsed.error.message, "string");
      server.close();
    });
  }

  it("rejects toolCallbackUrl outside BACKEND_BASE_URL and accepts same-origin callback", async () => {
    const server = createSidecarServer({
      token: TEST_TOKEN,
      backendBaseUrl: "http://backend:8081",
      createAgent: scriptedFactory([{ type: "agent_end", messages: [] }]),
    });
    await listen(server);

    const external = await post(
      server,
      "/v1/runs",
      validBody({
        tools: [{ name: "t", description: "d", parameters: {} }],
        toolCallbackUrl: "http://evil.example.com/steal",
      }),
      AUTH_HEADERS,
    );
    assert.equal(external.status, 400);
    assert.match(external.body, /BACKEND_BASE_URL/);

    const otherContainer = await post(
      server,
      "/v1/runs",
      validBody({
        tools: [{ name: "t", description: "d", parameters: {} }],
        toolCallbackUrl: "http://asr-worker:8790/v1/transcriptions",
      }),
      AUTH_HEADERS,
    );
    assert.equal(otherContainer.status, 400);

    const allowed = await post(
      server,
      "/v1/runs",
      validBody({
        tools: [{ name: "t", description: "d", parameters: {} }],
        toolCallbackUrl: "http://backend:8081/internal/ai-agent/tools",
      }),
      AUTH_HEADERS,
    );
    assert.equal(allowed.status, 200);
    server.close();

    const noBase = createSidecarServer({
      token: TEST_TOKEN,
      backendBaseUrl: "",
      createAgent: scriptedFactory([{ type: "agent_end", messages: [] }]),
    });
    await listen(noBase);
    const rejected = await post(
      noBase,
      "/v1/runs",
      validBody({
        tools: [{ name: "t", description: "d", parameters: {} }],
        toolCallbackUrl: "http://backend:8081/internal/ai-agent/tools",
      }),
      AUTH_HEADERS,
    );
    assert.equal(rejected.status, 400);
    noBase.close();
  });

  it("rejects non-http(s) baseUrl and proxy while allowing http proxy", async () => {
    const server = createSidecarServer({
      token: TEST_TOKEN,
      createAgent: scriptedFactory([{ type: "agent_end", messages: [] }]),
    });
    await listen(server);

    const badBase = await post(server, "/v1/runs", validBody({ baseUrl: "file:///etc/passwd" }), AUTH_HEADERS);
    assert.equal(badBase.status, 400);
    assert.match(badBase.body, /baseUrl/);

    const badProxy = await post(server, "/v1/runs", validBody({ proxy: "socks5://127.0.0.1:1080" }), AUTH_HEADERS);
    assert.equal(badProxy.status, 400);
    assert.match(badProxy.body, /proxy/);

    const goodProxy = await post(server, "/v1/runs", validBody({ proxy: "http://mihomo:7890" }), AUTH_HEADERS);
    assert.equal(goodProxy.status, 200);
    server.close();
  });

  it("reuses cached ProxyAgent instances with LRU eviction past cap", () => {
    const hot = getProxyAgent("http://mihomo:7890");
    const hotAgain = getProxyAgent("  http://mihomo:7890  ");
    const cold = getProxyAgent("http://mihomo:7891");
    assert.strictEqual(hot, hotAgain);
    assert.notStrictEqual(hot, cold);

    // 刷新 hot 的 LRU 顺序，使 cold 成为最早未使用的项
    assert.strictEqual(getProxyAgent("http://mihomo:7890"), hot);

    // 填入 MAX_PROXY_AGENTS - 1 个新代理：cold 应被淘汰，hot 仍应命中缓存
    for (let i = 0; i < MAX_PROXY_AGENTS - 1; i += 1) {
      getProxyAgent(`http://mihomo:${8000 + i}`);
    }
    assert.strictEqual(getProxyAgent("http://mihomo:7890"), hot);
    assert.notStrictEqual(getProxyAgent("http://mihomo:7891"), cold);
  });

  it("accepts openai-compatible relay provider and streams a run", async () => {
    const events: AgentEvent[] = [
      { type: "agent_start" } as AgentEvent,
      { type: "agent_end", messages: [] } as AgentEvent,
    ];
    const seen: Array<Record<string, unknown>> = [];
    const factory: AgentFactory = (input) => {
      seen.push({ provider: input.provider, baseUrl: input.baseUrl, model: input.model });
      return new FakeAgent(events);
    };
    const server = createSidecarServer({ token: TEST_TOKEN, createAgent: factory });
    await listen(server);
    const res = await post(
      server,
      "/v1/runs",
      validBody({
        provider: "openai",
        model: "gpt-4o-mini",
        baseUrl: "https://relay.example.com/v1",
      }),
      AUTH_HEADERS,
    );
    assert.equal(res.status, 200);
    const frames = parseSseFrames(res.body);
    assert.equal(frames[frames.length - 1].event, "run_end");
    assert.deepEqual(seen[0], {
      provider: "openai",
      baseUrl: "https://relay.example.com/v1",
      model: "gpt-4o-mini",
    });
    server.close();
  });

  it("400 when custom provider has empty baseUrl", async () => {
    const server = createSidecarServer({ token: TEST_TOKEN });
    await listen(server);
    const res = await post(
      server,
      "/v1/runs",
      validBody({ provider: "openai", baseUrl: "" }),
      AUTH_HEADERS,
    );
    assert.equal(res.status, 400);
    const parsed = JSON.parse(res.body) as { error: { message: string } };
    assert.match(parsed.error.message, /baseUrl/);
    server.close();
  });

  it("accepts deepseek provider and streams a run", async () => {
    const events: AgentEvent[] = [
      { type: "agent_start" } as AgentEvent,
      {
        type: "message_end",
        message: {
          role: "assistant",
          content: [{ type: "text", text: "hello from deepseek" }],
          timestamp: 1,
        },
      } as AgentEvent,
      { type: "agent_end", messages: [] } as AgentEvent,
    ];
    const seen: Array<Record<string, unknown>> = [];
    const factory: AgentFactory = (input) => {
      seen.push({ provider: input.provider, baseUrl: input.baseUrl, model: input.model });
      return new FakeAgent(events);
    };
    const server = createSidecarServer({ token: TEST_TOKEN, createAgent: factory });
    await listen(server);
    const res = await post(
      server,
      "/v1/runs",
      validBody({ provider: "deepseek", model: "deepseek-v4-flash", baseUrl: "https://api.deepseek.com" }),
      AUTH_HEADERS,
    );
    assert.equal(res.status, 200);
    const frames = parseSseFrames(res.body);
    assert.equal(frames[frames.length - 1].event, "run_end");
    assert.deepEqual(seen[0], {
      provider: "deepseek",
      baseUrl: "https://api.deepseek.com",
      model: "deepseek-v4-flash",
    });
    server.close();
  });
});

describe("tool callback client", () => {
  it("POSTs runId/toolName/args/toolCallId with token + content-type headers", async () => {
    let seen: { headers: IncomingMessage["headers"]; body: string } | undefined;
    const stub = createServer((req, res) => {
      const chunks: Buffer[] = [];
      req.on("data", (c: Buffer) => chunks.push(c));
      req.on("end", () => {
        seen = { headers: req.headers, body: Buffer.concat(chunks).toString("utf8") };
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ content: "done", isError: false }));
      });
    });
    await listen(stub);

    const result = await callRemoteTool({
      runId: "run-9",
      toolName: "query_my_tasks",
      args: { status: "open" },
      toolCallId: "tc-9",
      toolCallbackUrl: `http://127.0.0.1:${portOf(stub)}/internal/ai-agent/tools`,
      token: "tok-1",
    });

    assert.deepEqual(result, { content: "done", isError: false });
    assert.equal(seen?.headers["content-type"], "application/json");
    assert.equal(seen?.headers["x-sidecar-token"], "tok-1");
    assert.deepEqual(JSON.parse(seen?.body ?? "{}") satisfies Record<string, unknown>, {
      runId: "run-9",
      toolName: "query_my_tasks",
      args: { status: "open" },
      toolCallId: "tc-9",
    });
    stub.close();
  });
  it("preserves a supplied empty toolCallId instead of disguising it as legacy omission", async () => {
    let seen: Record<string, unknown> | undefined;
    const stub = await stubToolServer((body, res) => {
      seen = body as Record<string, unknown>;
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ content: "invalid id", isError: true }));
    });
    try {
      await assert.rejects(callRemoteTool({
        runId: "run-9",
        toolName: "save_artifact",
        args: {},
        toolCallId: "",
        toolCallbackUrl: `http://127.0.0.1:${portOf(stub)}/internal/ai-agent/tools`,
        token: "tok-1",
      }), /invalid id/);
      assert.equal(seen?.toolCallId, "");
    } finally {
      stub.close();
    }
  });
  it("propagates isError:true bodies as errors", async () => {
    const stub = await stubToolServer((_body, res) => {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ content: "boom", isError: true }));
    });
    await assert.rejects(
      callRemoteTool({
        runId: "r",
        toolName: "t",
        args: {},
        toolCallbackUrl: `http://127.0.0.1:${portOf(stub)}/x`,
      }),
      /boom/,
    );
    stub.close();
  });

  it("treats non-2xx as failure with status in the message", async () => {
    const stub = await stubToolServer((_body, res) => {
      res.writeHead(503);
      res.end("unavailable");
    });
    await assert.rejects(
      callRemoteTool({
        runId: "r",
        toolName: "t",
        args: {},
        toolCallbackUrl: `http://127.0.0.1:${portOf(stub)}/x`,
      }),
      /HTTP 503/,
    );
    stub.close();
  });
});

describe("SSE event relay", () => {
  it("emits contract frames for a scripted agent loop", async () => {
    const assistantMessage: AgentMessage = {
      role: "assistant",
      content: [{ type: "text", text: "Hello!" }],
      api: "openai-completions",
      provider: "zhipu",
      model: "glm-5.3",
      usage: {
        input: 1, output: 1, cacheRead: 0, cacheWrite: 0,
        totalTokens: 2, cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 },
      },
      stopReason: "stop",
      timestamp: 2,
    };
    const events: AgentEvent[] = [
      { type: "agent_start" },
      { type: "message_start", message: assistantMessage },
      { type: "message_update", message: assistantMessage, assistantMessageEvent: { type: "thinking_delta", delta: "hmm", contentIndex: 0, partial: assistantMessage } },
      { type: "message_update", message: assistantMessage, assistantMessageEvent: { type: "text_delta", delta: "Hello!", contentIndex: 0, partial: assistantMessage } },
      { type: "message_end", message: assistantMessage },
      { type: "tool_execution_start", toolCallId: "tc-1", toolName: "query_my_tasks", args: { status: "open" } },
      { type: "tool_execution_end", toolCallId: "tc-1", toolName: "query_my_tasks", result: { content: [{ type: "text", text: "3 tasks" }], details: {} }, isError: false },
      { type: "agent_end", messages: [assistantMessage] },
    ];
    const server = createSidecarServer({ token: TEST_TOKEN, createAgent: scriptedFactory(events) });
    await listen(server);
    const res = await post(server, "/v1/runs", validBody(), AUTH_HEADERS);

    assert.equal(res.status, 200);
    assert.match(String(res.headers["content-type"]), /text\/event-stream/);
    const frames = parseSseFrames(res.body);
    const names = frames.map((f) => f.event);
    assert.deepEqual(names, [
      "run_start",
      "message_start",
      "message_delta",
      "message_delta",
      "message_end",
      "tool_execution_start",
      "tool_execution_end",
      "run_end",
    ]);
    assert.deepEqual(frames[0].data, { runId: "run-1" });
    assert.deepEqual(frames[1].data, { index: 0 });
    assert.deepEqual(frames[2].data, { index: 0, delta: { type: "thinking_delta", text: "hmm" } });
    assert.deepEqual(frames[3].data, { index: 0, delta: { type: "text_delta", text: "Hello!" } });
    assert.equal((frames[4].data as { message: { role: string } }).message.role, "assistant");
    assert.deepEqual(frames[5].data, { toolCallId: "tc-1", toolName: "query_my_tasks", args: { status: "open" } });
    assert.equal((frames[6].data as { toolCallId: string }).toolCallId, "tc-1");
    assert.equal((frames[6].data as { isError: boolean }).isError, false);
    assert.equal((frames[6].data as { result: string }).result, "3 tasks");
    assert.deepEqual((frames[7].data as { newMessages: unknown[] }).newMessages, [assistantMessage]);
    server.close();
  });

  it("emits an error frame and closes on provider failure", async () => {
    const failingAgent: AgentLike = {
      subscribe: () => () => undefined,
      continue: async () => undefined,
      abort: () => undefined,
      get state() {
        return { errorMessage: "provider exploded" };
      },
    };
    const server = createSidecarServer({ token: TEST_TOKEN, createAgent: () => failingAgent });
    await listen(server);
    const res = await post(server, "/v1/runs", validBody(), AUTH_HEADERS);
    const frames = parseSseFrames(res.body);
    const last = frames[frames.length - 1];
    assert.equal(last.event, "error");
    assert.equal((last.data as { code: string }).code, "provider_error");
    server.close();
  });
});

describe("buildAgentTools", () => {
  it("delegates execution to the callback URL and throws on isError", async () => {
    const seen: Array<Record<string, unknown>> = [];
    const stub = await stubToolServer((body, res) => {
      seen.push(body as Record<string, unknown>);
      res.writeHead(200, { "Content-Type": "application/json" });
      if (body.toolName === "ok_tool") {
        res.end(JSON.stringify({ content: "fine", isError: false }));
      } else {
        res.end(JSON.stringify({ content: "bad tool", isError: true }));
      }
    });
    const tools = buildAgentTools({
      tools: [{ name: "ok_tool", description: "d", parameters: { type: "object", properties: {} } }],
      runId: "run-x",
      toolCallbackUrl: `http://127.0.0.1:${portOf(stub)}/cb`,
      token: "tk",
    });
    assert.equal(tools.length, 1);
    assert.equal(tools[0].name, "ok_tool");
    const ok = await tools[0].execute("call-1", {});
    assert.deepEqual(ok.content, [{ type: "text", text: "fine" }]);

    const failing = buildAgentTools({
      tools: [{ name: "bad_tool", description: "d", parameters: { type: "object", properties: {} } }],
      runId: "run-x",
      toolCallbackUrl: `http://127.0.0.1:${portOf(stub)}/cb`,
    });
    await assert.rejects(failing[0].execute("call-2", {}), /bad tool/);
    assert.equal(seen[0].toolCallId, "call-1");
    assert.equal(seen[1].toolCallId, "call-2");
    stub.close();
  });
});

describe("pruneMessages", () => {
  function systemMessage(text: string): AgentMessage {
    return { role: "system", content: text, timestamp: 0 } as unknown as AgentMessage;
  }

  function turnMessage(role: "user" | "assistant", text: string, timestamp: number): AgentMessage {
    return role === "user"
      ? ({ role, content: [{ type: "text", text }], timestamp } as unknown as AgentMessage)
      : ({
          role,
          content: [{ type: "text", text }],
          api: "openai-completions",
          provider: "deepseek",
          model: "deepseek-flash",
          usage: {
            input: 1,
            output: 1,
            cacheRead: 0,
            cacheWrite: 0,
            totalTokens: 2,
            cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 },
          },
          stopReason: "stop",
          timestamp,
        } as unknown as AgentMessage);
  }

  it("keeps system messages and the newest tail, dropping the oldest turns", () => {
    const system = systemMessage("system prompt");
    const messages: AgentMessage[] = [system];
    for (let i = 0; i < 100; i += 1) {
      messages.push(turnMessage(i % 2 === 0 ? "user" : "assistant", "x".repeat(1000), i + 1));
    }

    const pruned = pruneMessages(messages, 20_000);
    assert.ok(pruned.length < messages.length, "expected the transcript to be shortened");
    assert.equal(pruned[0], system, "system message must survive pruning");
    assert.deepEqual(pruned.slice(-PRUNE_KEEP_TAIL), messages.slice(-PRUNE_KEEP_TAIL));
    assert.ok(!pruned.includes(messages[1]), "the oldest turn must be dropped first");
    // Already fits now, so a second pass is a no-op.
    assert.equal(pruneMessages(pruned, 20_000), pruned);
  });

  it("leaves a transcript untouched when it fits or holds nothing but the tail", () => {
    const messages: AgentMessage[] = [
      systemMessage("sys"),
      turnMessage("user", "hi", 1),
      turnMessage("assistant", "hello", 2),
    ];
    assert.equal(pruneMessages(messages), messages); // default budget: unchanged
    assert.deepEqual(pruneMessages(messages, 1), messages); // nothing prunable outside the tail
    assert.ok(MAX_CONTEXT_CHARS > 0);
  });

  function assistantCallMessage(text: string, callIds: string[], timestamp: number): AgentMessage {
    return {
      role: "assistant",
      content: [
        { type: "text", text },
        ...callIds.map((id) => ({ type: "toolCall", id, name: "read_file", arguments: {} })),
      ],
      api: "openai-completions",
      provider: "deepseek",
      model: "deepseek-flash",
      usage: {
        input: 1,
        output: 1,
        cacheRead: 0,
        cacheWrite: 0,
        totalTokens: 2,
        cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 },
      },
      stopReason: "toolUse",
      timestamp,
    } as unknown as AgentMessage;
  }

  function toolResultMessage(toolCallId: string, text: string, timestamp: number): AgentMessage {
    return {
      role: "toolResult",
      toolCallId,
      toolName: "read_file",
      content: [{ type: "text", text }],
      isError: false,
      timestamp,
    } as unknown as AgentMessage;
  }

  function callIdsOf(list: AgentMessage[]): string[] {
    const ids: string[] = [];
    for (const message of list) {
      if (message.role !== "assistant") continue;
      const content = (message as unknown as { content?: Array<{ type?: string; id?: string }> }).content ?? [];
      for (const part of content) {
        if (part.type === "toolCall" && typeof part.id === "string") ids.push(part.id);
      }
    }
    return ids;
  }

  function resultIdsOf(list: AgentMessage[]): string[] {
    return list
      .filter((message) => message.role === "toolResult")
      .map((message) => (message as unknown as { toolCallId: string }).toolCallId);
  }

  it("drops a pruned tool call together with its tool results and never leaves an orphan toolResult", () => {
    const system = systemMessage("system prompt");
    const messages: AgentMessage[] = [system, turnMessage("user", "start", 0)];
    messages.push(assistantCallMessage("reading " + "a".repeat(2000), ["call-1"], 1));
    messages.push(toolResultMessage("call-1", "r".repeat(2000), 2));
    for (let i = 0; i < 40; i += 1) {
      messages.push(turnMessage(i % 2 === 0 ? "user" : "assistant", `${i}`.padEnd(2000, "f"), 10 + i));
      // A second call/result group buried in the middle of the filler.
      if (i === 20) {
        messages.push(assistantCallMessage("deeper " + "b".repeat(2000), ["call-2", "call-3"], 100));
        messages.push(toolResultMessage("call-2", "x".repeat(1000), 101));
        messages.push(toolResultMessage("call-3", "y".repeat(1000), 102));
      }
    }
    messages.push(turnMessage("user", "latest question", 999));

    const pruned = pruneMessages(messages, 40_000);
    assert.ok(pruned.length < messages.length, "expected the transcript to be shortened");
    assert.equal(pruned[0], system, "system message must survive pruning");
    assert.deepEqual(pruned.slice(-PRUNE_KEEP_TAIL), messages.slice(-PRUNE_KEEP_TAIL));

    const callIds = callIdsOf(pruned);
    const resultIds = resultIdsOf(pruned);
    // No orphan toolResult: every surviving result still has its call.
    for (const id of resultIds) {
      assert.ok(callIds.includes(id), `orphan toolResult ${id} survived pruning`);
    }
    // Pairing stays complete the other way too: no bare toolCall survives.
    for (const id of callIds) {
      assert.ok(resultIds.includes(id), `toolCall ${id} lost every toolResult`);
    }
    assert.equal(resultIds.length, new Set(resultIds).size, "tool results must not be duplicated");
    // The oldest group went out as a unit.
    assert.ok(!callIds.includes("call-1"), "the oldest tool call must be pruned");
    assert.ok(!resultIds.includes("call-1"), "pruning the call must take its result along");
    // Still idempotent once it fits.
    assert.equal(pruneMessages(pruned, 40_000), pruned);
  });

  it("returns the transcript unchanged when it fits, tool calls and results included", () => {
    const messages: AgentMessage[] = [
      systemMessage("sys"),
      turnMessage("user", "hi", 1),
      assistantCallMessage("calling", ["call-a"], 2),
      toolResultMessage("call-a", "done", 3),
      turnMessage("assistant", "final answer", 4),
    ];

    assert.equal(pruneMessages(messages, MAX_CONTEXT_CHARS), messages);
    assert.equal(pruneMessages(messages), messages);
    assert.equal(pruneMessages(pruneMessages(messages, 100_000), 100_000), messages);
    assert.deepEqual(callIdsOf(messages), ["call-a"]);
    assert.deepEqual(resultIdsOf(messages), ["call-a"]);
  });
});

describe("model definition resolution", () => {
  it("uses catalog cost/capabilities and only falls back for unknown models", () => {
    const catalogModel = catalogModelFor("deepseek", "deepseek-flash");
    const resolved = resolveModelDefinition("deepseek", "https://api.deepseek.com", "deepseek-flash");

    if (catalogModel) {
      assert.deepEqual(resolved.cost, catalogModel.cost);
      assert.ok(
        resolved.cost.input > 0 || resolved.cost.output > 0,
        `catalog cost must not be all zero: ${JSON.stringify(resolved.cost)}`,
      );
      assert.equal(resolved.contextWindow, catalogModel.contextWindow);
      assert.equal(resolved.maxTokens, catalogModel.maxTokens);
      assert.deepEqual(resolved.input, catalogModel.input);
      assert.ok(resolved.maxTokens > 8192, "catalog maxTokens must beat the old 8k cap");
      assert.ok(resolved.contextWindow > 200_000, "catalog contextWindow must beat the old 200k cap");
    } else {
      // No catalog data available in this environment: conservative fallback.
      assert.deepEqual(resolved.cost, { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 });
      assert.deepEqual(resolved.input, ["text"]);
      assert.equal(resolved.maxTokens, FALLBACK_MAX_TOKENS);
    }

    // Unknown model ids always take the fallback path, never invented prices.
    const unknown = resolveModelDefinition("deepseek", "https://api.deepseek.com", "not-a-catalog-model");
    assert.deepEqual(unknown.cost, { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 });
    assert.deepEqual(unknown.input, ["text"]);
    assert.equal(unknown.maxTokens, FALLBACK_MAX_TOKENS);
  });
});

describe("sessionId", () => {
  it("reaches the Agent constructor and the agent factory", async () => {
    const agent = buildPiAgent({
      runId: "run-1",
      provider: "deepseek",
      baseUrl: "https://api.deepseek.com",
      apiKey: "sk-test",
      model: "deepseek-flash",
      systemPrompt: "You are helpful.",
      messages: [{ role: "user", content: "hi", timestamp: 1 }],
      tools: [],
      sessionId: "sess-42",
    }) as unknown as { sessionId?: string };
    assert.equal(agent.sessionId, "sess-42");

    const withoutSession = buildPiAgent({
      runId: "run-2",
      provider: "deepseek",
      baseUrl: "https://api.deepseek.com",
      apiKey: "sk-test",
      model: "deepseek-flash",
      systemPrompt: "You are helpful.",
      messages: [{ role: "user", content: "hi", timestamp: 1 }],
      tools: [],
    }) as unknown as { sessionId?: string };
    assert.equal(withoutSession.sessionId, undefined);

    // And the HTTP body value survives validation into the factory input.
    let seen: AgentFactoryInput | undefined;
    const server = createSidecarServer({
      token: TEST_TOKEN,
      createAgent: (input: AgentFactoryInput) => {
        seen = input;
        return new FakeAgent([]);
      },
    });
    await listen(server);
    const res = await post(server, "/v1/runs", validBody({ sessionId: "sess-http" }), AUTH_HEADERS);
    assert.equal(res.status, 200);
    assert.equal(seen?.sessionId, "sess-http");
    server.close();
  });
});

describe("convertToLlm", () => {
  it("keeps the system message so systemPrompt and tool declarations reach the provider", async () => {
    const agent = buildPiAgent({
      runId: "run-1",
      provider: "deepseek",
      baseUrl: "https://api.deepseek.com",
      apiKey: "sk-test",
      model: "deepseek-flash",
      systemPrompt: "SYS-TEST-MARKER",
      messages: [{ role: "user", content: "hi", timestamp: 1 }],
      tools: [
        {
          name: "project_facts",
          description: "Read the recorded project facts",
          parameters: { type: "object", properties: {}, additionalProperties: false },
        },
      ] as unknown as AgentFactoryInput["tools"],
    }) as unknown as {
      convertToLlm: (messages: AgentMessage[]) => Array<{ role: string }> | Promise<Array<{ role: string }>>;
      state: { messages: AgentMessage[] };
    };

    const llmMessages = await agent.convertToLlm(agent.state.messages);
    const roles = llmMessages.map((m) => m.role);

    // Regression: the previous custom converter filtered to
    // user/assistant/toolResult and dropped the leading system message, so
    // requests reached the provider with roles:["user"] and n_tools=0.
    assert.ok(roles.includes("system"), `expected a system message, got [${roles.join(",")}]`);
    assert.ok(roles.includes("user"));

    const system = llmMessages[0] as unknown as { role: string; content: string; toolsAdded?: unknown[] };
    assert.equal(system.role, "system");
    assert.equal(system.content, "SYS-TEST-MARKER");
    assert.ok((system.toolsAdded?.length ?? 0) > 0, "system message must carry the tool declarations");
  });
});

after(() => {
  // each test closes its own server
});
