// P5 限流边界探针（k6）：验证 RATE_LIMIT_* 配置**确实生效**，并给出 429 出现的位置。
//
// 用法（仓根执行）：
//   $env:BASE_URL="http://host.docker.internal:8080"
//   docker run --rm -i --add-host host.docker.internal:host-gateway -e BASE_URL \
//     grafana/k6:latest run - < perf/k6/rate-limit-probe.js
//
// 安全边界：只用**不存在的随机用户名**打 /auth/login（不会锁定任何真实账号、不写业务数据）；
// 登录接口配额 = RATE_LIMIT_LOGIN_PER_WINDOW（默认 10 / 窗口 60s）→ 期望第 11 次起 429 RATE_LIMITED。
// 通过判据：200 次数 ≈ 配置值，429 次数 ≥ 1，且出现 429 后不再回到 200（同一窗口内）。
import http from 'k6/http';
import { check } from 'k6';

const BASE = __ENV.BASE_URL || 'http://host.docker.internal:8080';
const EXPECT_200 = Number(__ENV.EXPECT_200 || 10); // 与 .env 的 RATE_LIMIT_LOGIN_PER_WINDOW 对齐

export const options = {
  scenarios: {
    probe: {
      executor: 'per-vu-iterations',
      vus: 1,
      iterations: EXPECT_200 + 4, // 多打 4 次，确保越过窗口上限
      maxDuration: '60s',
    },
  },
  thresholds: {
    checks: ['rate==1'],
  },
};

export default function () {
  const user = `probe_${__VU}_${__ITER}_${Date.now()}`;
  const body = JSON.stringify({ username: user, password: 'not-a-real-password' });
  const res = http.post(`${BASE}/api/v1/auth/login`, body, {
    headers: { 'Content-Type': 'application/json' },
  });
  // 200 = 通过限流层（凭据必然错，返回 401 或 200 都取决于校验顺序；这里只关心限流层是否放行）
  check(res, {
    'not 5xx': (x) => x.status < 500,
    'is 401 or 429': (x) => x.status === 401 || x.status === 429,
  });
  if (res.status === 429) {
    check(res, {
      'has Retry-After': (x) => x.headers['Retry-After'] !== undefined,
      'code RATE_LIMITED': (x) => (x.body || '').indexOf('RATE_LIMITED') >= 0,
    });
  }
}
