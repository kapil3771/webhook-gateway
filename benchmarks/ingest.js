import http from 'k6/http';
import { check } from 'k6';
import execution from 'k6/execution';
import { Counter } from 'k6/metrics';

const rate = Number(__ENV.RATE || '25');
const baseUrl = (__ENV.BASE_URL || 'http://127.0.0.1:8080').replace(/\/$/, '');
const vus = Number(__ENV.PREALLOCATED_VUS || '20');
const apiKey = __ENV.GATEWAY_API_KEY;
const runId = __ENV.RUN_ID;

if (!apiKey || !runId) {
    throw new Error('Set GATEWAY_API_KEY and a fresh RUN_ID for this benchmark.');
}

const accepted = new Counter('accepted_events');

export const options = {
    summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
    scenarios: {
        ingest: {
            executor: 'constant-arrival-rate',
            rate,
            timeUnit: '1s',
            duration: __ENV.DURATION || '20s',
            preAllocatedVUs: vus,
            maxVUs: __ENV.PREALLOCATED_VUS ? vus : 80
        }
    },
    thresholds: {
        http_req_failed: ['rate<0.01'],
        http_req_duration: ['p(95)<250'],
        checks: ['rate==1'],
        dropped_iterations: ['count==0']
    }
};

export default function () {
    const key = `${runId}-${execution.scenario.iterationInTest}`;
    const response = http.post(`${baseUrl}/v1/events`, JSON.stringify({ benchmark: runId }), {
        headers: {
            Authorization: `Bearer ${apiKey}`,
            'Content-Type': 'application/json',
            'Idempotency-Key': key
        },
        redirects: 0
    });

    if (check(response, { 'accepted with an event ID': (result) => {
        if (result.status !== 202) return false;
        try {
            return typeof result.json('id') === 'string';
        } catch {
            return false;
        }
    } })) accepted.add(1);
}

export function handleSummary(data) {
    const values = name => data.metrics[name]?.values ?? {};
    const summary = {
        targetRequestsPerSecond: rate,
        preallocatedVUs: vus,
        accepted: values('accepted_events').count ?? 0,
        requests: values('http_reqs').count ?? 0,
        requestsPerSecond: values('http_reqs').rate ?? 0,
        failedRequestRate: values('http_req_failed').rate ?? 0,
        droppedIterations: values('dropped_iterations').count ?? 0,
        p50Milliseconds: values('http_req_duration').med,
        p95Milliseconds: values('http_req_duration')['p(95)'],
        p99Milliseconds: values('http_req_duration')['p(99)'],
        waitingP95Milliseconds: values('http_req_waiting')['p(95)'],
        blockedP95Milliseconds: values('http_req_blocked')['p(95)'],
        maxMilliseconds: values('http_req_duration').max
    };
    const output = JSON.stringify(summary, null, 2) + '\n';
    if (__ENV.SUMMARY_PATH) return { stdout: output, [__ENV.SUMMARY_PATH]: output };
    return { stdout: output };
}
