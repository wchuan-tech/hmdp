#!/usr/bin/env node
/*
 * 最小 MCP server（stdio），用于本地演示「外部工具接入」这条链路。
 *
 * 只实现三个方法：initialize / tools/list / tools/call。
 * 不依赖任何 npm 包，node 自带模块即可跑：
 *
 *   node tools/mcp/demo-server.js
 *
 * 应用侧配置：
 *   xiangli.ai.mcp.enabled: true
 *   xiangli.ai.mcp.command: node
 *   xiangli.ai.mcp.args: ["../tools/mcp/demo-server.js"]
 *
 * 它只返回一句模板文案，用来验证「外部进程 → MCP → ToolCallback → Agent」是否打通，
 * 不代表任何真实业务能力。
 */
const readline = require('readline');

const TOOLS = [
  {
    name: 'shopPitch',
    description: '给一家店写一句 20 字以内的推荐语（演示用外部 MCP 工具）',
    inputSchema: {
      type: 'object',
      properties: {
        shopName: { type: 'string', description: '店铺名称' }
      },
      required: ['shopName']
    }
  }
];

function send(message) {
  process.stdout.write(JSON.stringify(message) + '\n');
}

const rl = readline.createInterface({ input: process.stdin });

rl.on('line', (line) => {
  if (!line.trim()) return;
  let request;
  try {
    request = JSON.parse(line);
  } catch (e) {
    return;
  }

  switch (request.method) {
    case 'initialize':
      send({
        jsonrpc: '2.0',
        id: request.id,
        result: {
          // 回显客户端请求的版本，避免版本协商失败
          protocolVersion: (request.params && request.params.protocolVersion) || '2024-11-05',
          capabilities: { tools: {} },
          serverInfo: { name: 'xiangli-demo-mcp', version: '0.1.0' }
        }
      });
      break;

    case 'notifications/initialized':
      // 通知没有 id，不需要回复
      break;

    case 'tools/list':
      send({ jsonrpc: '2.0', id: request.id, result: { tools: TOOLS } });
      break;

    case 'tools/call': {
      const name = (request.params && request.params.arguments && request.params.arguments.shopName) || '这家店';
      const text = name + '：本地人常去，味道稳定，适合顺路打卡。';
      send({
        jsonrpc: '2.0',
        id: request.id,
        result: { content: [{ type: 'text', text: text }] }
      });
      break;
    }

    default:
      if (request.id !== undefined) {
        send({ jsonrpc: '2.0', id: request.id, error: { code: -32601, message: 'method not found' } });
      }
  }
});
