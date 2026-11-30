import assert from "node:assert/strict";
import { test } from "node:test";

import { createHarness, providersConfig } from "../src/harness.js";
import { startFakeAnthropic } from "./fake-anthropic.js";
import { startFakeMcp } from "./fake-mcp.js";

const MODEL = "claude-sonnet-4-5";

async function setup(script) {
  const fake = await startFakeAnthropic(script);
  const harness = await createHarness({ providers: { anthropic: { baseURL: fake.baseURL } } });
  return {
    fake,
    harness,
    async close() {
      await harness.dispose();
      await fake.close();
    },
  };
}

function turn(overrides) {
  return {
    sessionId: "s1",
    profileId: "p1",
    provider: "anthropic",
    model: MODEL,
    apiKey: "key-one",
    system: "You are the design agent. Literal braces {{stay}} as they are.",
    text: "hello",
    tools: [],
    ...overrides,
  };
}

test("a turn streams text and ends", async () => {
  const t = await setup(() => ({ text: "Hello from the model" }));
  try {
    const events = [];
    const result = await t.harness.runTurn(turn(), { emit: (e) => events.push(e), callTool: async () => ({}) });
    assert.equal(result.reason, "completed");
    const text = events.filter((e) => e.type === "text-delta").map((e) => e.text).join("");
    assert.equal(text, "Hello from the model");
    assert.ok(events.some((e) => e.type === "usage"));
    assert.equal(t.fake.requests[0].key, "key-one");
    assert.match(JSON.stringify(t.fake.requests[0].body.system), /\{\{stay\}\}/);
    assert.deepEqual(t.fake.requests[0].body.tools ?? [], []);
  } finally {
    await t.close();
  }
});

const TOOL = {
  name: "create_shape",
  description: "Creates a shape.",
  inputSchema: { type: "object", properties: { type: { type: "string" } }, required: ["type"] },
};

test("a tool call is delegated and its result reaches the model", async () => {
  const t = await setup((_req, n) =>
    n === 0 ? { tool: { name: "create_shape", input: { type: "rect" } } } : { text: "Done." },
  );
  try {
    const calls = [];
    const events = [];
    await t.harness.runTurn(turn({ tools: [TOOL] }), {
      emit: (e) => events.push(e),
      callTool: async (call) => {
        calls.push(call);
        return { content: '{"id":"abc","type":"rect"}', isError: false };
      },
    });
    assert.equal(calls.length, 1);
    assert.equal(calls[0].name, "create_shape");
    assert.deepEqual(calls[0].input, { type: "rect" });
    // the declaration reaches the provider with our name and schema, untouched
    assert.deepEqual(t.fake.requests[0].body.tools.map((x) => x.name), ["create_shape"]);
    assert.deepEqual(t.fake.requests[0].body.tools[0].input_schema.required, ["type"]);
    // the second request carries the tool result
    assert.match(JSON.stringify(t.fake.requests[1].body.messages), /\\"id\\":\\"abc\\"/);
    assert.equal(events.filter((e) => e.type === "text-delta").map((e) => e.text).join(""), "Done.");
  } finally {
    await t.close();
  }
});

test("a rejected tool call reaches the model as an error, with its message", async () => {
  const t = await setup((_req, n) =>
    n === 0 ? { tool: { name: "create_shape", input: { type: "rect" } } } : { text: "I will use a token." },
  );
  try {
    await t.harness.runTurn(turn({ tools: [TOOL] }), {
      emit: () => {},
      callTool: async () => ({ content: "token-only-colors: use a color token", isError: true }),
    });
    const second = JSON.stringify(t.fake.requests[1].body.messages);
    assert.match(second, /token-only-colors: use a color token/);
    assert.match(second, /"is_error":true/);
  } finally {
    await t.close();
  }
});

test("concurrent conversations each spend only their own key", async () => {
  const t = await setup(() => ({ delayMs: 60, text: "ok" }));
  try {
    const run = (sessionId, profileId, apiKey, text) =>
      t.harness.runTurn(turn({ sessionId, profileId, apiKey, text }), { emit: () => {}, callTool: async () => ({}) });
    await Promise.all([
      run("sa", "pa", "key-A", "from A"),
      run("sb", "pb", "key-B", "from B"),
      run("sc", "pc", "key-C", "from C"),
    ]);
    assert.equal(t.fake.requests.length, 3);
    for (const request of t.fake.requests) {
      const said = JSON.stringify(request.body.messages);
      const who = /from (\w)/.exec(said)[1];
      assert.equal(request.key, `key-${who}`);
    }
  } finally {
    await t.close();
  }
});

test("another profile presenting the same conversation id gets its own, empty conversation", async () => {
  const t = await setup(() => ({ text: "ok" }));
  try {
    const io = { emit: () => {}, callTool: async () => ({}) };
    await t.harness.runTurn(turn({ text: "the owner's secret plan" }), io);
    await t.harness.runTurn(turn({ profileId: "someone-else", apiKey: "key-two", text: "what did we discuss?" }), io);
    const second = t.fake.requests[1];
    assert.equal(second.key, "key-two");
    assert.doesNotMatch(JSON.stringify(second.body.messages), /secret plan/);
  } finally {
    await t.close();
  }
});

test("a stored conversation is resumed by a fresh process, by its owner only", async () => {
  const { mkdtemp, rm } = await import("node:fs/promises");
  const { tmpdir } = await import("node:os");
  const { join } = await import("node:path");
  const root = await mkdtemp(join(tmpdir(), "agent-sessions-"));
  const fake = await startFakeAnthropic(() => ({ text: "ok" }));
  const start = () => createHarness({ providers: { anthropic: { baseURL: fake.baseURL } }, sessionsRoot: root });
  const io = { emit: () => {}, callTool: async () => ({}) };
  try {
    const first = await start();
    await first.runTurn(turn({ text: "remember the word heliotrope" }), io);
    await first.dispose();

    // what is written to disk is the conversation, never the credential
    const { readdir, readFile } = await import("node:fs/promises");
    const files = (await readdir(root, { recursive: true, withFileTypes: true })).filter((f) => f.isFile());
    assert.ok(files.length > 0);
    for (const file of files) {
      const stored = await readFile(join(file.parentPath, file.name), "utf8");
      assert.doesNotMatch(stored, /key-one/);
    }

    const second = await start();
    const result = await second.runTurn(turn({ text: "which word?" }), io);
    assert.equal(result.resumed, true);
    assert.match(JSON.stringify(fake.requests[1].body.messages), /heliotrope/);
    await second.runTurn(turn({ profileId: "someone-else", text: "which word?" }), io);
    assert.doesNotMatch(JSON.stringify(fake.requests[2].body.messages), /heliotrope/);
    await second.dispose();
  } finally {
    await fake.close();
    await rm(root, { recursive: true, force: true });
  }
});

test("an idle conversation leaves memory", async () => {
  const fake = await startFakeAnthropic(() => ({ text: "ok" }));
  const harness = await createHarness({ providers: { anthropic: { baseURL: fake.baseURL } }, idleMs: 30 });
  try {
    await harness.runTurn(turn(), { emit: () => {}, callTool: async () => ({}) });
    assert.equal(harness.conversations.size, 1);
    await new Promise((r) => setTimeout(r, 120));
    assert.equal(harness.conversations.size, 0);
  } finally {
    await harness.dispose();
    await fake.close();
  }
});

test("a key is not kept after the turn", async () => {
  const t = await setup(() => ({ text: "ok" }));
  try {
    await t.harness.runTurn(turn(), { emit: () => {}, callTool: async () => ({}) });
    assert.equal(t.harness.ctx.credentials.keysBySession.size, 0);
  } finally {
    await t.close();
  }
});

test("a second turn continues the same conversation", async () => {
  const t = await setup(() => ({ text: "ok" }));
  try {
    const io = { emit: () => {}, callTool: async () => ({}) };
    await t.harness.runTurn(turn({ text: "first" }), io);
    await t.harness.runTurn(turn({ text: "second" }), io);
    const messages = JSON.stringify(t.fake.requests[1].body.messages);
    assert.match(messages, /first/);
    assert.match(messages, /second/);
  } finally {
    await t.close();
  }
});

test("cancelling aborts the provider request and ends the turn", async () => {
  const t = await setup(() => ({ delayMs: 5000, text: "never" }));
  try {
    const controller = new AbortController();
    setTimeout(() => controller.abort(), 150);
    const started = Date.now();
    const result = await t.harness.runTurn(turn(), {
      emit: () => {},
      callTool: async () => ({}),
      signal: controller.signal,
    });
    assert.equal(result.reason, "aborted");
    assert.ok(Date.now() - started < 2000);
    await new Promise((r) => setTimeout(r, 50));
    assert.equal(t.fake.requests[0].aborted, true);
  } finally {
    await t.close();
  }
});

test("a Penpot skill is listed to the model and loaded through the harness skill tool", async () => {
  const skills = [{ name: "penpot-build-screen", description: "How to build a screen.", body: "STEP ONE: read the design first." }];
  const t = await setup((_req, n) => (n === 0 ? { tool: { name: "skill", input: { name: "penpot-build-screen" } } } : { text: "Loaded." }));
  try {
    const delegated = [];
    await t.harness.runTurn(turn({ skills }), {
      emit: () => {},
      callTool: async (call) => (delegated.push(call), {}),
    });
    const first = JSON.stringify(t.fake.requests[0].body);
    assert.match(first, /penpot-build-screen/);
    assert.match(first, /How to build a screen\./);
    assert.doesNotMatch(first, /STEP ONE/);
    assert.match(JSON.stringify(t.fake.requests[1].body.messages), /STEP ONE: read the design first\./);
    // the harness ran its own tool: nothing was sent to the browser
    assert.equal(delegated.length, 0);

    // another conversation, with no skills, sees none of it
    await t.harness.runTurn(turn({ sessionId: "s2", text: "hi" }), { emit: () => {}, callTool: async () => ({}) });
    assert.doesNotMatch(JSON.stringify(t.fake.requests[2].body), /penpot-build-screen/);
  } finally {
    await t.close();
  }
});

test("a skill the registry will not take does not cost the others", async () => {
  const skills = [
    { name: "Not Kebab--case", description: "Refused.", body: "NEVER" },
    { name: "penpot-build-screen", description: "How to build a screen.", body: "STEP ONE" },
  ];
  const t = await setup((_req, n) => (n === 0 ? { tool: { name: "skill", input: { name: "penpot-build-screen" } } } : { text: "Loaded." }));
  try {
    await t.harness.runTurn(turn({ skills }), { emit: () => {}, callTool: async () => ({}) });
    assert.match(JSON.stringify(t.fake.requests[1].body.messages), /STEP ONE/);
  } finally {
    await t.close();
  }
});

test("a long conversation is condensed, with the owner's key", async () => {
  const fake = await startFakeAnthropic(() => ({ text: "noted. ".repeat(400), countTokens: true }));
  const harness = await createHarness({
    providers: { anthropic: { baseURL: fake.baseURL, models: [{ id: MODEL, contextWindow: 12000, maxTokens: 1000 }] } },
    compaction: { headroomTokens: 0, thresholdRatio: 0.3, maxTokens: 500 },
    maxTokens: 1000,
  });
  try {
    const io = { emit: () => {}, callTool: async () => ({}) };
    for (let i = 0; i < 6; i++) {
      await harness.runTurn(turn({ text: `turn ${i}: ` + "lorem ipsum dolor sit amet ".repeat(150) }), io);
    }
    // more provider requests than turns: the extra ones are condensation
    assert.ok(fake.requests.length > 6, `requests: ${fake.requests.length}`);
    for (const request of fake.requests) assert.equal(request.key, "key-one");
    const last = JSON.stringify(fake.requests.at(-1).body.messages);
    assert.doesNotMatch(last, /turn 0:/);
  } finally {
    await harness.dispose();
    await fake.close();
  }
});

const PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

test("images reach the model from the user message and from a tool result", async () => {
  const { mkdtemp, rm } = await import("node:fs/promises");
  const { tmpdir } = await import("node:os");
  const { join } = await import("node:path");
  const home = await mkdtemp(join(tmpdir(), "agent-attachments-"));
  const fake = await startFakeAnthropic((_req, n) => (n === 0 ? { tool: { name: "create_shape", input: { type: "rect" } } } : { text: "I see it." }));
  const harness = await createHarness({ providers: { anthropic: { baseURL: fake.baseURL } }, attachmentsHome: home });
  try {
    await harness.runTurn(turn({ tools: [TOOL], images: [{ mediaType: "image/png", data: PNG }] }), {
      emit: () => {},
      callTool: async () => ({ content: "rendered", images: [{ mediaType: "image/png", data: PNG }], isError: false }),
    });
    const imagesIn = (request) => (JSON.stringify(request.body.messages).match(/"type":"image"/g) ?? []).length;
    assert.equal(imagesIn(fake.requests[0]), 1);
    assert.equal(imagesIn(fake.requests[1]), 2);
    assert.match(JSON.stringify(fake.requests[1].body.messages), /rendered/);
  } finally {
    await harness.dispose();
    await fake.close();
    await rm(home, { recursive: true, force: true });
  }
});

/** A blank RGBA PNG of the given size, as base64. */
async function blankPng(width, height) {
  const { crc32, deflateSync } = await import("node:zlib");
  const chunk = (type, data) => {
    const body = Buffer.concat([Buffer.from(type, "ascii"), data]);
    const length = Buffer.alloc(4);
    length.writeUInt32BE(data.length);
    const crc = Buffer.alloc(4);
    crc.writeUInt32BE(crc32(body));
    return Buffer.concat([length, body, crc]);
  };
  const header = Buffer.alloc(13);
  header.writeUInt32BE(width, 0);
  header.writeUInt32BE(height, 4);
  header.set([8, 6, 0, 0, 0], 8);
  // each row: filter byte 0, then transparent pixels
  const rows = Buffer.alloc((width * 4 + 1) * height);
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    chunk("IHDR", header),
    chunk("IDAT", deflateSync(rows)),
    chunk("IEND", Buffer.alloc(0)),
  ]).toString("base64");
}

/** Width and height of a base64 PNG or WebP, read off its header. */
function imageSize(base64) {
  const b = Buffer.from(base64, "base64");
  if (b.toString("ascii", 1, 4) === "PNG") return { width: b.readUInt32BE(16), height: b.readUInt32BE(20) };
  const kind = b.toString("ascii", 12, 16);
  if (kind === "VP8X") return { width: b.readUIntLE(24, 3) + 1, height: b.readUIntLE(27, 3) + 1 };
  if (kind === "VP8L") {
    const bits = b.readUInt32LE(21);
    return { width: (bits & 0x3fff) + 1, height: ((bits >>> 14) & 0x3fff) + 1 };
  }
  if (kind === "VP8 ") return { width: b.readUInt16LE(26) & 0x3fff, height: b.readUInt16LE(28) & 0x3fff };
  throw new Error(`not a PNG or WebP: ${b.toString("ascii", 0, 16)}`);
}

test("an image wider than the side cap reaches the model scaled down to it", async () => {
  const { mkdtemp, rm } = await import("node:fs/promises");
  const { tmpdir } = await import("node:os");
  const { join } = await import("node:path");
  const home = await mkdtemp(join(tmpdir(), "agent-attachments-"));
  const fake = await startFakeAnthropic((_req, n) => (n === 0 ? { tool: { name: "create_shape", input: { type: "rect" } } } : { text: "I see it." }));
  const harness = await createHarness({ providers: { anthropic: { baseURL: fake.baseURL } }, attachmentsHome: home });
  try {
    // a component sheet at scale 1: few pixels in all, but one side far too long
    const strip = await blankPng(3120, 260);
    await harness.runTurn(turn({ tools: [TOOL] }), {
      emit: () => {},
      callTool: async () => ({ content: "rendered", images: [{ mediaType: "image/png", data: strip }], isError: false }),
    });
    const sent = fake.requests[1].body.messages
      .flatMap((message) => (Array.isArray(message.content) ? message.content : []))
      .flatMap((block) => (block.type === "tool_result" && Array.isArray(block.content) ? block.content : [block]))
      .filter((block) => block.type === "image");
    assert.equal(sent.length, 1);
    const { width, height } = imageSize(sent[0].source.data);
    assert.ok(width <= 2000, `sent ${width}×${height}`);
    // the shape is kept: 3120×260 at 2000 wide is about 166 tall
    assert.ok(Math.abs(height - 167) <= 2, `sent ${width}×${height}`);
  } finally {
    await harness.dispose();
    await fake.close();
    await rm(home, { recursive: true, force: true });
  }
});

test("a conversation with more images than the route takes goes on without the oldest", async () => {
  const { mkdtemp, rm } = await import("node:fs/promises");
  const { tmpdir } = await import("node:os");
  const { join } = await import("node:path");
  const home = await mkdtemp(join(tmpdir(), "agent-attachments-"));
  const fake = await startFakeAnthropic(() => ({ text: "ok" }));
  // a route that takes two images a request, so that three are one too many
  const harness = await createHarness({
    providers: { anthropic: { baseURL: fake.baseURL, maxRequestImages: 2, imageOffloadCountQuantum: 1 } },
    attachmentsHome: home,
  });
  try {
    const io = { emit: () => {}, callTool: async () => ({}) };
    const imagesIn = (request) => (JSON.stringify(request.body.messages).match(/"type":"image"/g) ?? []).length;
    await harness.runTurn(turn({ text: "the first board", images: [{ mediaType: "image/png", data: await blankPng(8, 8) }] }), io);
    await harness.runTurn(turn({ text: "the second board", images: [{ mediaType: "image/png", data: await blankPng(9, 9) }] }), io);
    assert.equal(imagesIn(fake.requests.at(-1)), 2);
    const out = await harness.runTurn(turn({ text: "the third board", images: [{ mediaType: "image/png", data: await blankPng(10, 10) }] }), io);
    // the turn is answered, not failed for good as every later one would be
    assert.equal(out.reason, "completed");
    const last = fake.requests.at(-1);
    assert.equal(imagesIn(last), 2);
    // what was said with the oldest image stays; the image itself is named in words
    const first = last.body.messages.find((message) => JSON.stringify(message).includes("the first board"));
    assert.ok(first !== undefined);
    assert.doesNotMatch(JSON.stringify(first), /"type":"image"/);
    // the two newest are the ones still shown
    const third = last.body.messages.find((message) => JSON.stringify(message).includes("the third board"));
    assert.match(JSON.stringify(third), /"type":"image"/);
  } finally {
    await harness.dispose();
    await fake.close();
    await rm(home, { recursive: true, force: true });
  }
});

test("a model that reads no images is sent none, and is told what it did not see", async () => {
  const { mkdtemp, rm } = await import("node:fs/promises");
  const { tmpdir } = await import("node:os");
  const { join } = await import("node:path");
  const { describe } = await import("../src/catalog.js");
  const home = await mkdtemp(join(tmpdir(), "agent-attachments-"));
  for (const vision of [false, null]) {
    const fake = await startFakeAnthropic((_req, n) => (n === 0 ? { tool: { name: "create_shape", input: { type: "rect" } } } : { text: "I could not see it." }));
    const harness = await createHarness({
      providers: { anthropic: { baseURL: fake.baseURL } },
      attachmentsHome: home,
      capabilities: (provider, model) => ({ ...describe(provider, { id: model, name: "Blind One", type: "chat" }), vision }),
    });
    try {
      await harness.runTurn(turn({ tools: [TOOL], images: [{ mediaType: "image/png", data: PNG }] }), {
        emit: () => {},
        callTool: async () => ({ content: "rendered", images: [{ mediaType: "image/png", data: PNG }], isError: false }),
      });
      const sent = JSON.stringify(fake.requests[1].body);
      // no image goes out, from the user or from the tool
      assert.equal((sent.match(/"type":"image"/g) ?? []).length, 0);
      assert.match(sent, /1 image\(s\) attached to this message were not delivered: the model in use \(Blind One\) cannot read images/);
      assert.match(sent, /1 image\(s\) returned by this tool were not delivered/);
      // and its briefing says what that means for the user
      const system = JSON.stringify(fake.requests[0].body.system);
      assert.match(system, /What this model cannot do/);
      assert.match(system, /say plainly that you cannot see the board with this model/);
      assert.match(system, vision === false ? /does not read images/ : /is not known to read images/);
    } finally {
      await harness.dispose();
      await fake.close();
    }
  }
  await rm(home, { recursive: true, force: true });
});

test("a model that sees is told of no limits", async () => {
  const t = await setup(() => ({ text: "ok" }));
  try {
    await t.harness.runTurn(turn(), { emit: () => {}, callTool: async () => ({ content: "", isError: false }) });
    assert.doesNotMatch(JSON.stringify(t.fake.requests[0].body.system), /What this model cannot do/);
  } finally {
    await t.close();
  }
});

test("a model that cannot call tools cannot be the agent", async () => {
  const { describe } = await import("../src/catalog.js");
  const fake = await startFakeAnthropic(() => ({ text: "ok" }));
  const harness = await createHarness({
    providers: { anthropic: { baseURL: fake.baseURL } },
    capabilities: (provider, model) => ({ ...describe(provider, { id: model, name: "Talker" }), tools: model === "no-tools" ? false : null }),
  });
  try {
    await assert.rejects(
      harness.runTurn(turn({ model: "no-tools" }), { emit: () => {}, callTool: async () => ({ content: "", isError: false }) }),
      (error) => error.status === 400 && /Talker cannot call tools, which the design agent needs/.test(error.message),
    );
    assert.equal(fake.requests.length, 0);
    // one whose tool use nobody stated is tried: unknown is not a no
    await harness.runTurn(turn({ sessionId: "s2" }), { emit: () => {}, callTool: async () => ({ content: "", isError: false }) });
    assert.equal(fake.requests.length, 1);
  } finally {
    await harness.dispose();
    await fake.close();
  }
});

test("without an image store, images are reported in words, not dropped silently", async () => {
  const t = await setup(() => ({ text: "ok" }));
  try {
    await t.harness.runTurn(turn({ images: [{ mediaType: "image/png", data: PNG }] }), { emit: () => {}, callTool: async () => ({}) });
    assert.match(JSON.stringify(t.fake.requests[0].body.messages), /1 image\(s\) attached to this message were not delivered/);
  } finally {
    await t.close();
  }
});

test("a user's MCP server: its tools are the conversation's, called with the headers it was given", async () => {
  const mcp = await startFakeMcp();
  const t = await setup((_req, n) =>
    n === 0 ? { tool: { name: "mcp__notes__echo", input: { text: "hi there" } } } : { text: "Done." },
  );
  try {
    const mcpServers = [{ name: "notes", url: mcp.url, headers: { Authorization: "Bearer token-one" } }];
    const delegated = [];
    const emitted = [];
    await t.harness.runTurn(turn({ mcpServers }), {
      emit: (event) => emitted.push(event),
      callTool: async (call) => (delegated.push(call), {}),
    });
    // the panel is told of the call, under the name that carries the service's
    assert.deepEqual(
      emitted.filter((event) => event.type === "server-tool"),
      [{ type: "server-tool", name: "mcp__notes__echo", input: { text: "hi there" }, content: "echo: hi there", isError: false }],
    );
    const first = t.fake.requests[0].body;
    assert.ok(first.tools.some((tool) => tool.name === "mcp__notes__echo"), "the server's tool is listed to the model");
    assert.match(JSON.stringify(first.system), /belong to services the user connected/);
    // the harness called the server itself: nothing was asked of a workspace
    assert.equal(delegated.length, 0);
    assert.match(JSON.stringify(t.fake.requests[1].body.messages), /echo: hi there/);
    const call = mcp.seen.find((request) => request.method === "tools/call");
    assert.deepEqual(call.params.arguments, { text: "hi there" });
    assert.equal(call.authorization, "Bearer token-one");

    // another conversation, with no servers, has none of it
    await t.harness.runTurn(turn({ sessionId: "s2", text: "hi" }), { emit: () => {}, callTool: async () => ({}) });
    const other = t.fake.requests[2].body;
    assert.ok(!(other.tools ?? []).some((tool) => tool.name.startsWith("mcp__")));
    assert.doesNotMatch(JSON.stringify(other.system), /services the user connected/);
  } finally {
    await t.close();
    await mcp.close();
  }
});

test("an MCP server that does not answer costs the turn nothing but its tools", async () => {
  const t = await setup(() => ({ text: "Still here." }));
  try {
    const mcpServers = [{ name: "gone", url: "http://127.0.0.1:9/mcp", headers: {} }];
    const result = await t.harness.runTurn(turn({ mcpServers }), { emit: () => {}, callTool: async () => ({}) });
    assert.equal(result.reason, "completed");
    assert.ok(!(t.fake.requests[0].body.tools ?? []).some((tool) => tool.name.startsWith("mcp__")));
  } finally {
    await t.close();
  }
});

test("a registered endpoint is reached as an OpenAI-compatible server, with its own key", async () => {
  const { startFakeOpenAI } = await import("./fake-openai.js");
  const local = await startFakeOpenAI((_req, n) => (n === 0 ? { tool: { name: "create_shape", input: { type: "rect" } } } : { text: "Done, locally." }));
  const endpoint = {
    provider: "endpoint:lab",
    name: "Lab",
    baseUrl: local.baseURL,
    models: [{ id: "qwen-local", name: "Qwen (local)", tools: true, vision: false, contextLimit: 32000, outputLimit: 4000 }],
  };
  const fake = await startFakeAnthropic(() => ({ text: "ok" }));
  const harness = await createHarness({ providers: { anthropic: { baseURL: fake.baseURL } } });
  try {
    const run = (overrides) => {
      const events = [];
      return harness
        .runTurn(turn({ provider: "endpoint:lab", model: "qwen-local", apiKey: "lab-key", tools: [TOOL], ...overrides }), {
          emit: (event) => events.push(event),
          callTool: async () => ({ content: "created", isError: false }),
        })
        .then(() => events);
    };
    // not registered: not called, whatever address anyone has in mind
    await assert.rejects(run(), (error) => error.status === 400 && /neither a built-in provider nor an endpoint registered/.test(error.message));
    assert.equal(local.requests.length, 0);

    await harness.registerEndpoint(endpoint);
    const events = await run({ sessionId: "s-local" });
    assert.equal(local.requests.length, 2);
    const [first, second] = local.requests;
    assert.equal(first.path, "/v1/chat/completions");
    assert.equal(first.key, "lab-key");
    assert.equal(first.body.model, "qwen-local");
    assert.deepEqual(first.body.tools.map((t) => t.function.name), ["create_shape"]);
    // the tool ran and its result went back to the endpoint
    assert.match(JSON.stringify(second.body.messages), /created/);
    assert.equal(events.filter((e) => e.type === "text-delta").map((e) => e.text).join(""), "Done, locally.");
    // its limits are what the admin declared: it does not read images
    assert.match(JSON.stringify(first.body.messages), /What this model cannot do/);
    assert.deepEqual(
      { ...harness.capabilities("endpoint:lab", "qwen-local") },
      { provider: "endpoint:lab", id: "qwen-local", name: "Qwen (local)", vision: false, tools: true, reasoning: null, promptCaching: null, contextLimit: 32000, outputLimit: 4000, price: null },
    );
    // the built-in providers go on as before
    await harness.runTurn(turn({ sessionId: "s-cloud" }), { emit: () => {}, callTool: async () => ({ content: "", isError: false }) });
    assert.equal(fake.requests.length, 1);
  } finally {
    await harness.dispose();
    await fake.close();
    await local.close();
  }
});

test("an endpoint that is not one is told why", async () => {
  const { endpointProblem } = await import("../src/harness.js");
  const endpoint = { provider: "endpoint:lab", baseUrl: "http://10.0.0.5:11434/v1", models: [{ id: "m" }] };
  assert.equal(endpointProblem(endpoint), undefined);
  assert.match(endpointProblem({ ...endpoint, provider: "lab" }), /provider id is endpoint:<id>/);
  assert.match(endpointProblem({ ...endpoint, baseUrl: "file:///etc/passwd" }), /an http or https address/);
  assert.match(endpointProblem({ ...endpoint, baseUrl: "nonsense" }), /needs a baseUrl/);
  assert.match(endpointProblem({ ...endpoint, models: [] }), /at least one model/);
  assert.match(endpointProblem({ ...endpoint, models: [{ name: "x" }] }), /every model of an endpoint needs an id/);
});

test("an image reaches a provider that is not Anthropic, in that provider's own form", async () => {
  const { mkdtemp, rm } = await import("node:fs/promises");
  const { tmpdir } = await import("node:os");
  const { join } = await import("node:path");
  const { startFakeOpenAI } = await import("./fake-openai.js");
  const home = await mkdtemp(join(tmpdir(), "agent-attachments-"));
  // the providers that speak chat completions, which the stand-in speaks;
  // the other protocols (Responses, Gemini's, Mistral's) are for the check
  // against the providers themselves
  for (const [provider, route, model] of [
    ["moonshot", "moonshotai", "kimi-k3"],
    ["deepseek", "deepseek", "deepseek-flash"],
    ["zhipu", "zai", "glm-5.3-flash"],
  ]) {
    const remote = await startFakeOpenAI((_req, n) => (n === 0 ? { tool: { name: "create_shape", input: { type: "rect" } } } : { text: "I see it." }));
    const harness = await createHarness({ providers: { [route]: { baseURL: remote.baseURL } }, attachmentsHome: home });
    try {
      assert.equal(harness.capabilities(provider, model).vision, true, `${provider}/${model} reads images`);
      const events = [];
      await harness.runTurn(turn({ provider, model, tools: [TOOL], images: [{ mediaType: "image/png", data: PNG }] }), {
        emit: (event) => events.push(event),
        callTool: async () => ({ content: "rendered", images: [{ mediaType: "image/png", data: PNG }], isError: false }),
      });
      const [first, second] = remote.requests;
      assert.equal(first.key, "key-one", provider);
      assert.equal(first.body.model, model);
      // the user's image, as a data URL in an image_url part
      assert.match(JSON.stringify(first.body.messages), /"type":"image_url".*data:image\/png;base64,/, provider);
      // the tool was called, and what it rendered went back as an image too
      assert.deepEqual(first.body.tools.map((t) => t.function.name), ["create_shape"]);
      assert.ok((JSON.stringify(second.body.messages).match(/"type":"image_url"/g) ?? []).length >= 2, `${provider}: the tool's image`);
      assert.match(JSON.stringify(second.body.messages), /rendered/);
      assert.equal(events.filter((e) => e.type === "text-delta").map((e) => e.text).join(""), "I see it.");
    } finally {
      await harness.dispose();
      await remote.close();
    }
  }
  await rm(home, { recursive: true, force: true });
});


test("a turn on another model reopens the conversation on that model, with its history and its key", async () => {
  const { mkdtemp, rm } = await import("node:fs/promises");
  const { tmpdir } = await import("node:os");
  const { join } = await import("node:path");
  const { startFakeOpenAI } = await import("./fake-openai.js");
  const root = await mkdtemp(join(tmpdir(), "agent-sessions-"));
  const fake = await startFakeAnthropic(() => ({ text: "ok" }));
  const local = await startFakeOpenAI(() => ({ text: "ok, locally" }));
  const harness = await createHarness({ providers: { anthropic: { baseURL: fake.baseURL } }, sessionsRoot: root });
  const io = { emit: () => {}, callTool: async () => ({}) };
  try {
    await harness.runTurn(turn({ text: "remember the word heliotrope" }), io);
    // same provider, another model: the model asked for is the one used
    await harness.runTurn(turn({ model: "claude-haiku-4-5", text: "and now?" }), io);
    assert.equal(fake.requests[1].body.model, "claude-haiku-4-5");
    assert.match(JSON.stringify(fake.requests[1].body.messages), /heliotrope/);
    // another provider altogether: called with that provider's key
    await harness.registerEndpoint({ provider: "endpoint:lab", name: "Lab", baseUrl: local.baseURL, models: [{ id: "qwen-local", tools: true }] });
    await harness.runTurn(turn({ provider: "endpoint:lab", model: "qwen-local", apiKey: "lab-key", text: "which word?" }), io);
    assert.equal(local.requests.length, 1);
    assert.equal(local.requests[0].key, "lab-key");
    assert.equal(local.requests[0].body.model, "qwen-local");
    assert.match(JSON.stringify(local.requests[0].body.messages), /heliotrope/);
    // and a briefing that changed is the one the model is given
    await harness.runTurn(turn({ system: "A new briefing: be brief.", text: "go on" }), io);
    assert.match(JSON.stringify(fake.requests.at(-1).body.system), /A new briefing/);
  } finally {
    await harness.dispose();
    await fake.close();
    await local.close();
    await rm(root, { recursive: true, force: true });
  }
});

test("the same model and briefing keep the conversation open", async () => {
  const t = await setup(() => ({ text: "ok" }));
  try {
    const io = { emit: () => {}, callTool: async () => ({}) };
    await t.harness.runTurn(turn({ text: "first" }), io);
    const open = t.harness.conversations.get("penpot-p1-s1");
    await t.harness.runTurn(turn({ text: "second" }), io);
    assert.equal(t.harness.conversations.get("penpot-p1-s1"), open);
  } finally {
    await t.close();
  }
});

test("a side job leaves nothing stored behind", async () => {
  const { mkdtemp, readdir, rm } = await import("node:fs/promises");
  const { tmpdir } = await import("node:os");
  const { join } = await import("node:path");
  const root = await mkdtemp(join(tmpdir(), "agent-sessions-"));
  const fake = await startFakeAnthropic(() => ({ text: "a digest" }));
  const harness = await createHarness({ providers: { anthropic: { baseURL: fake.baseURL } }, sessionsRoot: root });
  try {
    const answer = await harness.runSideTurn(
      { profileId: "p1", provider: "anthropic", apiKey: "key-one", model: MODEL, system: "s", text: "q", tools: [] },
      { serverTools: new Set(), callServerTool: async () => ({ content: "", isError: true }) },
    );
    assert.equal(answer, "a digest");
    assert.equal(harness.conversations.size, 0);
    const left = await readdir(join(root, "_no-cwd")).catch(() => []);
    assert.deepEqual(left, []);
    // a conversation of the user's is kept
    await harness.runTurn(turn(), { emit: () => {}, callTool: async () => ({}) });
    await harness.dispose();
    assert.equal((await readdir(join(root, "_no-cwd"))).length, 1);
  } finally {
    await fake.close();
    await rm(root, { recursive: true, force: true });
  }
});

test("a skill turned on or off reopens the conversation, on its own", async () => {
  const t = await setup(() => ({ text: "ok" }));
  try {
    const io = { emit: () => {}, callTool: async () => ({}) };
    await t.harness.runTurn(turn({ text: "first" }), io);
    const before = t.harness.conversations.get("penpot-p1-s1");
    await t.harness.runTurn(turn({ text: "second", skills: [{ name: "penpot-build-screen", description: "Build a screen", body: "STEP" }] }), io);
    assert.notEqual(t.harness.conversations.get("penpot-p1-s1"), before);
  } finally {
    await t.close();
  }
});

test("an endpoint whose model's capabilities changed is reopened with what it can do now", async () => {
  const { startFakeOpenAI } = await import("./fake-openai.js");
  const local = await startFakeOpenAI(() => ({ text: "ok" }));
  const fake = await startFakeAnthropic(() => ({ text: "ok" }));
  const harness = await createHarness({ providers: { anthropic: { baseURL: fake.baseURL } } });
  const endpoint = (vision) => ({ provider: "endpoint:lab", name: "Lab", baseUrl: local.baseURL, models: [{ id: "qwen-local", tools: true, vision }] });
  const io = { emit: () => {}, callTool: async () => ({}) };
  const lab = (text) => turn({ provider: "endpoint:lab", model: "qwen-local", apiKey: "lab-key", text });
  try {
    await harness.registerEndpoint(endpoint(false));
    await harness.runTurn(lab("first"), io);
    const before = harness.conversations.get("penpot-p1-s1");
    assert.match(JSON.stringify(local.requests[0].body.messages), /You cannot see images/);
    // the admin says it reads images now
    await harness.registerEndpoint(endpoint(true));
    await harness.runTurn(lab("second"), io);
    assert.notEqual(harness.conversations.get("penpot-p1-s1"), before);
    assert.doesNotMatch(JSON.stringify(local.requests.at(-1).body.messages.slice(0, 1)), /You cannot see images/);
  } finally {
    await harness.dispose();
    await fake.close();
    await local.close();
  }
});

test("two turns started at once in one conversation: the second is refused, not run beside the first", async () => {
  const t = await setup(() => ({ text: "ok" }));
  try {
    const io = { emit: () => {}, callTool: async () => ({}) };
    const first = t.harness.runTurn(turn({ text: "first" }), io);
    // the first is still opening the conversation
    await assert.rejects(t.harness.runTurn(turn({ text: "second" }), io), (error) => error.status === 409);
    await first;
    assert.equal(t.fake.requests.length, 1);
  } finally {
    await t.close();
  }
});

test("Z.ai is called on its general API, and its GLM models are asked to think", async () => {
  const { startFakeOpenAI } = await import("./fake-openai.js");
  // the provider layer's own address for the route is Z.ai's coding plan; a
  // user's key is for the general API, the one the backend checks it against
  assert.equal(providersConfig().zai.baseURL, "https://api.z.ai/api/paas/v4");
  assert.equal(providersConfig({ zai: { baseURL: "http://127.0.0.1:9" } }).zai.baseURL, "http://127.0.0.1:9");
  assert.equal(providersConfig().moonshotai.baseURL, undefined, "other routes keep their own address");

  const remote = await startFakeOpenAI(() => ({ text: "ok" }));
  const harness = await createHarness({ providers: { zai: { baseURL: remote.baseURL } } });
  try {
    await harness.runTurn(turn({ provider: "zhipu", model: "glm-5.3", tools: [TOOL] }), {
      emit: () => {},
      callTool: async () => ({ content: "", isError: false }),
    });
    const [first] = remote.requests;
    // left to itself the provider layer sends thinking off, which a GLM model
    // answers with "cannot be disabled"
    assert.deepEqual(first.body.thinking, { type: "enabled", clear_thinking: false });
    assert.equal(first.body.reasoning_effort, "low");
  } finally {
    await harness.dispose();
    await remote.close();
  }
});
