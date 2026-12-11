// Checkout capacity probe for a RUNNING Shopverse stack (never run against production).
//
//   docker run --rm -i --network host -e GATEWAY_URL=http://localhost:8080 \
//     -e SHOPVERSE_USER=<user> -e SHOPVERSE_PASSWORD=<password> \
//     grafana/k6 run - < dev-tools/testing/load/checkout-load.k6.js
//
// Each iteration is one real checkout: create checkout -> place order with a
// unique Idempotency-Key. The Order -> Inventory -> Payment SAGA then runs
// asynchronously over Kafka, so this measures API admission latency and error
// rate under load, not end-to-end SAGA completion time (see README.md).
import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const GATEWAY_URL = __ENV.GATEWAY_URL || 'http://localhost:8080';
const USERNAME = __ENV.SHOPVERSE_USER;
const PASSWORD = __ENV.SHOPVERSE_PASSWORD;
const PRODUCT_ID = Number(__ENV.PRODUCT_ID || 101);
const PEAK_RPS = Number(__ENV.PEAK_RPS || 10);
const DURATION = __ENV.DURATION || '2m';

const placeOrderLatency = new Trend('shopverse_place_order_duration', true);
const businessRejections = new Counter('shopverse_business_rejections'); // 409/422, e.g. stock exhausted
const unexpectedFailures = new Counter('shopverse_unexpected_failures'); // 5xx, 401/403, timeouts

export const options = {
  scenarios: {
    checkout: {
      executor: 'ramping-arrival-rate',
      startRate: 1,
      timeUnit: '1s',
      preAllocatedVUs: 20,
      maxVUs: 100,
      stages: [
        { target: PEAK_RPS, duration: '30s' }, // ramp
        { target: PEAK_RPS, duration: DURATION }, // hold
        { target: 0, duration: '15s' }, // drain
      ],
    },
  },
  thresholds: {
    // Starting budgets for the local Compose stack; tune from measured runs.
    shopverse_place_order_duration: ['p(95)<1500', 'p(99)<3000'],
    shopverse_unexpected_failures: ['count==0'],
    http_req_failed: ['rate<0.05'],
  },
};

export function setup() {
  if (!USERNAME || !PASSWORD) {
    fail('Set SHOPVERSE_USER and SHOPVERSE_PASSWORD (a seeded local test account).');
  }
  const res = http.post(
    `${GATEWAY_URL}/auth/login`,
    JSON.stringify({ username: USERNAME, password: PASSWORD }),
    { headers: { 'Content-Type': 'application/json' } },
  );
  const token = res.status === 200 ? res.json('token') : null;
  if (!token) {
    fail(`Login failed with HTTP ${res.status}; is the stack up and the account seeded?`);
  }
  return { token };
}

export default function (data) {
  const correlationId = `k6-${__VU}-${__ITER}`;
  const headers = {
    'Content-Type': 'application/json',
    Authorization: `Bearer ${data.token}`,
    'X-Correlation-Id': correlationId,
  };

  const checkout = http.post(
    `${GATEWAY_URL}/api/v1/checkouts`,
    JSON.stringify({
      items: [{ productId: PRODUCT_ID, quantity: 1 }],
      shippingAddress: {
        recipientName: 'Load Test',
        phoneNumber: '+910000000000',
        line1: 'Load Street 1',
        city: 'Bengaluru',
        state: 'Karnataka',
        postalCode: '560001',
        country: 'IN',
      },
    }),
    { headers, tags: { step: 'create_checkout' } },
  );
  if (!classify(checkout, 'create checkout', 201, 200)) {
    return;
  }

  const placed = http.post(
    `${GATEWAY_URL}/api/v1/checkouts/${checkout.json('checkoutId')}/place-order`,
    JSON.stringify({ checkoutVersion: checkout.json('version') }),
    { headers: { ...headers, 'Idempotency-Key': `${correlationId}-${Date.now()}` }, tags: { step: 'place_order' } },
  );
  placeOrderLatency.add(placed.timings.duration);
  classify(placed, 'place order', 201, 200);
}

// Success -> checked; 409/422 -> expected business rejection; anything else is a failure.
function classify(res, name, ...okStatuses) {
  if (okStatuses.includes(res.status)) {
    return check(res, { [`${name} accepted`]: () => true });
  }
  if (res.status === 409 || res.status === 422) {
    businessRejections.add(1);
  } else {
    unexpectedFailures.add(1);
  }
  return false;
}
