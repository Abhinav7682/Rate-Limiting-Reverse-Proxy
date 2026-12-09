import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const TARGET_URL = __ENV.TARGET_URL || 'http://localhost:8080/api/echo';
// Fresh key per test execution ensures the bucket starts at full capacity (100 tokens).
const BURST_API_KEY = __ENV.API_KEY || `k6-burst-${Date.now()}`;

const allowedCounter = new Counter('allowed_200_requests');
const rateLimitedCounter = new Counter('rate_limited_429_requests');
const unexpectedStatusCounter = new Counter('unexpected_status_requests');

export const options = {
  scenarios: {
    burst: {
      executor: 'shared-iterations',
      vus: 20,
      iterations: 300,
      maxDuration: '15s',
    },
  },
  // Tell k6 that HTTP 429 is an expected outcome during burst verification, while 200 also passes.
  thresholds: {
    allowed_200_requests: ['count>0', 'count<=200'],
    rate_limited_429_requests: ['count>0'],
    unexpected_status_requests: ['count==0'],
    checks: ['rate==1.0'],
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
  const res = http.get(TARGET_URL, {
    headers: {
      'X-API-Key': BURST_API_KEY,
    },
    // Mark both 200 and 429 as expected statuses so http_req_failed only tracks unexpected failures.
    responseCallback: http.expectedStatuses(200, 429),
    tags: { name: 'proxy_ratelimit_burst' },
  });

  if (res.status === 200) {
    allowedCounter.add(1);
    check(res, {
      '200 has X-RateLimit-Limit=100': (r) => getHeader(r.headers, 'X-RateLimit-Limit') === '100',
      '200 has numeric X-RateLimit-Remaining >= 0': (r) => {
        const val = Number(getHeader(r.headers, 'X-RateLimit-Remaining'));
        return Number.isInteger(val) && val >= 0;
      },
    });
  } else if (res.status === 429) {
    rateLimitedCounter.add(1);
    check(res, {
      '429 has X-RateLimit-Limit=100': (r) => getHeader(r.headers, 'X-RateLimit-Limit') === '100',
      '429 has X-RateLimit-Remaining=0': (r) => getHeader(r.headers, 'X-RateLimit-Remaining') === '0',
      '429 has Retry-After >= 1': (r) => {
        const retryAfter = Number(getHeader(r.headers, 'Retry-After'));
        return Number.isInteger(retryAfter) && retryAfter >= 1;
      },
      '429 body is JSON with status 429': (r) => {
        try {
          const body = r.json();
          return body && body.status === 429;
        } catch (_) {
          return false;
        }
      },
    });
  } else {
    unexpectedStatusCounter.add(1);
    check(res, {
      'status is 200 or 429': () => false,
    });
  }
}
