import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import http from 'node:http';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const rules = JSON.parse(fs.readFileSync(path.join(here, 'rules.json'), 'utf8'));

function spawnScript(script, cwd, env) {
  return new Promise((resolve, reject) => {
    const child = spawn('sh', [script, '开始今晚的夜间批'], { cwd, env });
    let stdout = '';
    let stderr = '';
    child.stdout.on('data', (chunk) => { stdout += chunk; });
    child.stderr.on('data', (chunk) => { stderr += chunk; });
    child.on('error', reject);
    child.on('close', (code) => resolve({ code, stdout, stderr }));
  });
}

function listen(server) {
  return new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
}

test('22:00 rule 经 rule.to→agent command/program 实际 POST 新夜间批接口', async () => {
  const nightRules = rules.rules.filter((rule) => rule.when?.cron === '0 22 * * *');
  assert.equal(nightRules.length, 1, '仓库样例只能有一条 22:00 夜间定时规则');
  const rule = nightRules[0];
  assert.equal(rule.to, 'night-batch');

  const agent = rules.agents[rule.to];
  assert.ok(agent, 'rule.to 必须解析到已装载的 command agent');
  assert.equal(path.dirname(agent.program), rule.cwd);
  assert.equal(path.basename(agent.program), 'night-batch-trigger.sh');
  assert.equal(path.basename(agent.command[0]), 'night-batch-trigger.sh');
  assert.deepEqual(agent.command.slice(1), ['{prompt}']);

  // 触发提示只发起，不把事实、制品、晨报步骤写回规则。
  for (const forbidden of ['project_facts', 'save_artifact', 'save_daily_brief', '1)']) {
    assert.equal(rule.prompt.includes(forbidden), false, `触发提示不应包含 ${forbidden}`);
  }

  // 第二个 22:30 旧夜跑已删除；07:00 旧补发规则和旧 command 绑定保持原样。
  assert.equal(rules.rules.some((item) => item.when?.cron === '30 22 * * 1-5'), false);
  const legacyBrief = rules.rules.find((item) => item.when?.cron === '0 7 * * 1-5');
  assert.ok(legacyBrief, '07:00 旧补发规则必须保留');
  assert.equal(legacyBrief.to, 'huji');
  assert.equal(path.basename(rules.agents[legacyBrief.to].program), 'run-huji-agent.sh');
  assert.equal(legacyBrief.prompt.includes('今日晨报已存在'), true);

  const requests = [];
  const server = http.createServer((req, res) => {
    let body = '';
    req.on('data', (chunk) => { body += chunk; });
    req.on('end', () => {
      requests.push({ url: req.url, body, headers: req.headers });
      const payload = JSON.stringify({
        code: 200,
        message: 'success',
        data: { id: 9, runNo: 'NR-20261204-220000-abcd', status: 'SUCCEEDED' },
      });
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(payload);
    });
  });
  await listen(server);
  const port = server.address().port;
  const sourceScript = path.join(here, path.basename(agent.program));
  // 只把被测脚本原字节复制到独有临时目录：那里没有 env.sh，也不会继承真实 HUJI_*。
  const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'night-batch-rules-test-'));
  const tempScript = path.join(tempDir, 'night-batch-trigger.sh');
  fs.copyFileSync(sourceScript, tempScript);
  fs.chmodSync(tempScript, 0o755);
  assert.equal(fs.existsSync(path.join(tempDir, 'env.sh')), false);

  const baseEnv = {
    PATH: process.env.PATH,
    HUJI_BASE_URL: `http://127.0.0.1:${port}`,
    HUJI_TOKEN: 'synthetic-sidecar-token',
    HUJI_AGENT_USER_ID: '7',
    HUJI_PROJECT_ID: '1',
    HUJI_BIZ_DATE: '',
  };

  try {
    const normal = await spawnScript(tempScript, tempDir, baseEnv);
    assert.equal(normal.code, 0, normal.stderr);
    assert.equal(requests.length, 1);
    assert.equal(requests[0].url, '/internal/project-context/night-batch');
    assert.equal(requests[0].headers['x-sidecar-token'], 'synthetic-sidecar-token');
    assert.match(requests[0].headers['content-type'], /^application\/json/);
    assert.equal(Object.hasOwn(JSON.parse(requests[0].body), 'bizDate'), false);

    const explicit = await spawnScript(tempScript, tempDir, {
      ...baseEnv,
      HUJI_BIZ_DATE: '2026-12-04',
    });
    assert.equal(explicit.code, 0, explicit.stderr);
    assert.equal(requests.length, 2);
    assert.equal(requests[1].url, '/internal/project-context/night-batch');
    assert.equal(requests[1].headers['x-sidecar-token'], 'synthetic-sidecar-token');
    assert.match(requests[1].headers['content-type'], /^application\/json/);
    assert.equal(JSON.parse(requests[1].body).bizDate, '2026-12-04');
  } finally {
    fs.rmSync(tempDir, { recursive: true, force: true });
    await new Promise((resolve) => server.close(resolve));
  }
});
