import http from 'k6/http';
import { check } from 'k6';

const TARGET_URL = __ENV.TARGET_URL || 'http://localhost:8080/api/echo?delayMs=50';

export const options = {
  stages: [
    { duration: '10s', target: 600 }, // Ramp above Tomcat's 200-platform-thread default
    { duration: '30s', target: 600 }, // Sustained 600-VU steady-state saturation load
    { duration: '5s', target: 0 },    // Graceful ramp down
  ],
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
  thresholds: {
    http_req_failed: ['rate<0.01'], // Ensure <1% errors (no unexpected 429/5xx)
  },
};

function getHeader(headers, targetName) {
  const lower = targetName.toLowerCase();
  for (const key of Object.keys(headers)) {
    if (key.toLowerCase() === lower) {
      return headers[key];
    }
  }
  return undefined;
}

export default function () {
  // Unique key per VU/iteration isolates pure proxy + upstream throughput from per-client 429s.
  const apiKey = `k6-load-${__VU}-${__ITER}`;

  const res = http.get(TARGET_URL, {
    headers: {
      'X-API-Key': apiKey,
    },
    tags: { name: 'proxy_echo' },
  });

  check(res, {
    'status is 200': (r) => r.status === 200,
    'has X-RateLimit-Limit header': (r) => getHeader(r.headers, 'X-RateLimit-Limit') !== undefined,
    'has X-RateLimit-Remaining header': (r) => getHeader(r.headers, 'X-RateLimit-Remaining') !== undefined,
  });
}
