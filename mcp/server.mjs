import { createServer } from "node:http";
import { timingSafeEqual } from "node:crypto";
import { pathToFileURL } from "node:url";
import { McpServer, createMcpHandler } from "@modelcontextprotocol/server";
import {
  toNodeHandler,
  localhostHostValidation,
  localhostOriginValidation,
} from "@modelcontextprotocol/node";
import { z } from "zod";

const cities = ["杭州", "上海", "北京", "广州", "深圳", "成都", "南京"];
const date = z.string().regex(/^\d{4}-\d{2}-\d{2}$/);
const annotations = {
  readOnlyHint: true,
  destructiveHint: false,
  idempotentHint: true,
  openWorldHint: false,
};
const result = (value) => ({
  content: [{ type: "text", text: JSON.stringify(value) }],
  structuredContent: value,
});

/** 每个HTTP请求拥有独立的SDK server/transport；不存储任何组织数据或用户会话。 */
function createMcpServer(kind) {
  const server = new McpServer({ name: `travel-${kind}`, version: "1.0.0" });
  if (kind === "weather") {
    server.registerTool(
      "forecast",
      {
        description: "确定性演示天气，不代表真实预报",
        annotations,
        inputSchema: z.object({ city: z.enum(cities), date }).strict(),
        outputSchema: z
          .object({
            mode: z.literal("DEMO"),
            city: z.enum(cities),
            date,
            condition: z.string(),
            minCelsius: z.number().int(),
            maxCelsius: z.number().int(),
          })
          .strict(),
      },
      async ({ city, date }) =>
        result({
          mode: "DEMO",
          city,
          date,
          condition: "演示多云",
          minCelsius: 12 + cities.indexOf(city),
          maxCelsius: 20 + cities.indexOf(city),
        }),
    );
  } else {
    const chunk = z
      .object({ id: z.string().max(100), text: z.string().max(1600) })
      .strict();
    server.registerTool(
      "search",
      {
        description:
          "仅检索本次请求提供的授权制度片段，返回引用标识；不跨请求保存语料",
        annotations,
        inputSchema: z
          .object({
            question: z.string().min(2).max(500),
            chunks: z.array(chunk).max(100),
          })
          .strict(),
        outputSchema: z
          .object({
            mode: z.literal("DEMO"),
            matches: z
              .array(
                z
                  .object({ id: z.string(), score: z.number().min(0).max(1) })
                  .strict(),
              )
              .max(5),
          })
          .strict(),
      },
      async ({ question, chunks }) => {
        const terms = [
          ...new Set(
            question.match(/[\p{Script=Han}]{2}|[a-zA-Z0-9]+/gu) ?? [],
          ),
        ];
        const matches = chunks
          .map((chunk) => ({
            id: chunk.id,
            score: terms.length
              ? terms.filter((term) => chunk.text.includes(term)).length /
                terms.length
              : 0,
          }))
          .filter((match) => match.score > 0)
          .sort((a, b) => b.score - a.score || a.id.localeCompare(b.id))
          .slice(0, 5);
        return result({ mode: "DEMO", matches });
      },
    );
  }
  return server;
}

/** 仅监听loopback，随机服务令牌来自环境；HTTP请求体与并发有硬上限。 */
export function createService(kind, token) {
  if (!["weather", "policy"].includes(kind) || !token || token.length < 32)
    throw new Error("Invalid MCP service configuration");
  const host = localhostHostValidation(),
    origin = localhostOriginValidation();
  const handler = createMcpHandler(() => createMcpServer(kind), {
    legacy: "reject",
    responseMode: "json",
    maxRequestBodySize: 262144,
  });
  const handle = toNodeHandler(handler);
  let active = 0;
  const http = createServer(async (request, response) => {
    if (!host(request, response) || !origin(request, response)) return;
    if (request.method === "GET" && request.url === "/health") {
      response
        .writeHead(200, { "Content-Type": "application/json" })
        .end(JSON.stringify({ status: "UP", service: kind }));
      return;
    }
    const received = Buffer.from(request.headers.authorization ?? ""),
      expected = Buffer.from(`Bearer ${token}`);
    if (
      received.length !== expected.length ||
      !timingSafeEqual(received, expected)
    ) {
      response.writeHead(401).end();
      return;
    }
    if (request.url !== "/mcp") {
      response.writeHead(404).end();
      return;
    }
    if (request.method !== "POST") {
      response.writeHead(405, { Allow: "POST" }).end();
      return;
    }
    if (active >= 16) {
      response.writeHead(429).end();
      return;
    }
    active++;
    try {
      const buffers = [];
      let size = 0;
      for await (const buffer of request) {
        size += buffer.length;
        if (size > 262144) {
          response.writeHead(413).end();
          return;
        }
        buffers.push(buffer);
      }
      let body;
      try {
        body = JSON.parse(Buffer.concat(buffers).toString("utf8"));
      } catch {
        response
          .writeHead(400, { "Content-Type": "application/json" })
          .end(
            JSON.stringify({
              jsonrpc: "2.0",
              error: { code: -32700, message: "Parse error" },
            }),
          );
        return;
      }
      await handle(request, response, body);
    } catch {
      // SDK或协议异常不输出输入或服务令牌，也不伪造工具成功。
      if (!response.headersSent) response.writeHead(500).end();
      else response.end();
    } finally {
      active--;
    }
  });
  http.requestTimeout = 5000;
  http.headersTimeout = 5000;
  http.on("close", () => {
    void handler.close().catch(() => console.error("MCP handler close failed"));
  });
  return http;
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const kind = process.env.MCP_SERVICE;
  const service = createService(kind, process.env.MCP_SERVICE_TOKEN);
  service.listen(kind === "weather" ? 8098 : 8099, "127.0.0.1", () =>
    console.log(`MCP ${kind} ready (DEMO data)`),
  );
}
