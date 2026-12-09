// P5 读接口压测（k6）：QPS / P95 / 错误率三阈值
//
// 用法（仓根执行；实例已起）：
//   $env:BASE_URL="http://host.docker.internal:8080"
//   $env:API_TOKEN=(Select-String -Path .env -Pattern '^API_TOKEN=').Line -replace '^API_TOKEN=',''
//   docker run --rm -i --add-host host.docker.internal:host-gateway \
//     -e BASE_URL -e API_TOKEN grafana/k6:latest run - < perf/k6/list-read.js
//
// 口径：只打**只读**接口（列表 / 状态计数 / 版本 / 限额），不写库、不建任务。
// 阈值（gate）：http_req_failed < 1%，P95 < 300 ms，checks 100%。达不到即 exit 99，CI/本地都可直接判红。
import http from 'k6/http';
import { check } from 'k6';

const BASE = __ENV.BASE_URL || 'http://host.docker.internal:8080';
const TOKEN = __ENV.API_TOKEN || '';

export const options = {
  scenarios: {
    read_mix: {
      executor: 'ramping-vus',
      startVUs: 1,
      stages: [
        { duration: '10s', target: 20 },  // 爬坡
        { duration: '20s', target: 20 },  // 稳态
        { duration: '5s', target: 0 },    // 收尾
      ],
      gracefulRampDown: '2s',
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    http_req_duration: ['p(95)<300'],
    checks: ['rate==1'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

const AUTH = { headers: { Authorization: `Bearer ${TOKEN}` } };

export default function () {
  // 4 个只读端点轮转（写接口不参与，避免污染台账/配额）
  const r = Math.random();
  let res;
  if (r < 0.45) {
    res = http.get(`${BASE}/api/v1/tasks?limit=20`, AUTH);          // 列表（真实主路径）
  } else if (r < 0.70) {
    res = http.get(`${BASE}/api/v1/tasks/counts`, AUTH);            // 状态计数
  } else if (r < 0.90) {
    res = http.get(`${BASE}/api/v1/version`);                        // 免鉴权构建信息
  } else {
    res = http.get(`${BASE}/api/v1/limits`);                         // 免鉴权限额上界
  }
  check(res, {
    'status 200': (x) => x.status === 200,
    'json body': (x) => (x.headers['Content-Type'] || '').indexOf('json') >= 0,
  });
}
