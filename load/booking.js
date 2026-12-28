import http from 'k6/http';
import { Counter, Rate } from 'k6/metrics';
import { fail, sleep } from 'k6';

const base = __ENV.BASE_URL || 'http://localhost:8080';
const vus = Number(__ENV.USERS || 100);
const headers = { 'Content-Type': 'application/json', 'X-Requested-With': 'SeatLock' };
const holds = new Counter('holds');
const confirmed = new Counter('successful_bookings');
const conflicts = new Counter('conflicts');
const throttled = new Counter('throttled');
const errors = new Rate('unexpected_errors');
const paymentRetries = new Counter('payment_retries');

export const options = {
  setupTimeout: '12m',
  scenarios: { race: { executor: 'per-vu-iterations', vus, iterations: 1, maxDuration: '90s' } },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    holds: ['count==1'], successful_bookings: ['count==1'], unexpected_errors: ['rate==0'],
    'http_req_duration{phase:hold}': ['med>=0'],
    'http_reqs{phase:hold}': ['count==' + vus],
  },
};

export function setup() {
  const event = http.get(base + '/api/events').json().find(e => e.active && !e.highDemand);
  if (!event) fail('Need an active event without a waiting room');
  const seat = http.get(base + '/api/events/' + event.id + '/seats').json().find(s => s.status === 'AVAILABLE');
  if (!seat) fail('Need one available seat');
  const run = Date.now();
  const tokens = [];
  for (let start = 0; start < vus; start += 8) {
    const requests = Array.from({ length: Math.min(8, vus - start) }, (_, i) => [
      'POST', base + '/api/auth/register', JSON.stringify({
        name: 'Load Test', email: 'race-' + run + '-' + (start + i) + '@example.com',
        password: 'Load!' + Math.random().toString(36) + run,
      }), { headers },
    ]);
    for (const response of http.batch(requests)) {
      if (!response.cookies.SL_ACCESS) fail('Registration failed ' + response.status + ' at user ' + tokens.length);
      tokens.push(response.cookies.SL_ACCESS[0].value);
    }
  }
  console.log(JSON.stringify({ run, eventId: event.id, seatId: seat.id, vus }));
  return { tokens, run, eventId: event.id, seatId: seat.id };
}

export default function ({ tokens, run, eventId, seatId }) {
  http.cookieJar().set(base + '/', 'SL_ACCESS', tokens[__VU - 1]);
  const response = http.post(base + '/api/bookings', JSON.stringify({
    eventId, seatId, key: 'race-' + run + '-' + __VU,
  }), { headers, tags: { phase: 'hold' }, responseCallback: http.expectedStatuses(200, 201, 409, 429) });
  const won = [200, 201].includes(response.status);
  holds.add(Number(won));
  conflicts.add(Number(response.status === 409));
  throttled.add(Number(response.status === 429));
  let paid = false;
  if (won) {
    let payment;
    for(let attempt=0;attempt<4;attempt++){
    payment = http.post(base + '/api/bookings/' + response.json('id') + '/pay', '{}',
      { headers, tags: { phase: 'pay' }, responseCallback: http.expectedStatuses(200,429) });
    if(payment.status!==429)break;
    paymentRetries.add(1);sleep(1);
    }
    if(payment.status!==200)console.error('Payment failed status='+payment.status+' body='+payment.body);
    paid = payment.status === 200 && payment.json('status') === 'CONFIRMED';
  }
  confirmed.add(Number(paid));
  errors.add(won ? !paid : ![409, 429].includes(response.status));
}
