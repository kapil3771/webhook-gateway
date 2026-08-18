"use strict";

const byId = id => document.getElementById(id);
const connection = byId("connection");
const workspace = byId("workspace");
const deliveries = byId("deliveries");
const details = byId("details");
const attempts = byId("attempts");
const previous = byId("previous");
const next = byId("next");
const moreAttempts = byId("more-attempts");
const stateSelect = byId("state");
const refresh = byId("refresh");
const disconnect = byId("disconnect");
const replayButton = byId("replay");

const labels = {
    pending: "Pending", delivering: "Delivering", succeeded: "Succeeded",
    failed: "Retry scheduled", dead: "Dead letter"
};
const dates = new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" });

let apiKey = "";
let listRequest;
let attemptRequest;
let replayRequest;
let cursors = [null];
let nextCursor = null;
let attemptCursor = null;

function element(tag, text) {
    const node = document.createElement(tag);
    node.textContent = text;
    return node;
}

function formatDate(value) {
    const date = new Date(value);
    return value && Number.isFinite(date.getTime()) ? dates.format(date) : "—";
}

function notice(message) {
    byId("notice").textContent = message;
    byId("notice").hidden = !message;
}

function clearDetails() {
    attemptRequest?.abort();
    attemptCursor = null;
    details.replaceChildren();
    details.hidden = true;
    attempts.replaceChildren();
    byId("attempt-section").hidden = true;
    moreAttempts.hidden = true;
    replayButton.hidden = true;
    byId("detail-status").textContent = "Select a delivery to see its attempts.";
}

function signOut(message = "") {
    listRequest?.abort();
    replayRequest?.abort();
    replayRequest = null;
    clearDetails();
    apiKey = "";
    deliveries.replaceChildren();
    byId("api-key").value = "";
    stateSelect.value = "";
    cursors = [null];
    nextCursor = null;
    workspace.hidden = true;
    connection.hidden = false;
    disconnect.hidden = true;
    notice(message);
    byId("api-key").focus();
}

async function requestApi(path, signal, method = "GET") {
    const response = await fetch(path, {
        method,
        signal,
        headers: {
            Authorization: `Bearer ${apiKey}`,
            Accept: "application/json",
            ...(method === "POST" ? { "Content-Type": "application/json" } : {})
        },
        body: method === "POST" ? "{}" : undefined,
        credentials: "omit",
        cache: "no-store",
        redirect: "error"
    });

    if (response.status === 401 && !signal.aborted) {
        signOut("The API key was rejected. Enter a valid key to reconnect.");
    }
    if (!response.ok) {
        throw Object.assign(new Error(`HTTP ${response.status}`), { status: response.status });
    }
    return response.json();
}

function setPagination(busy) {
    previous.disabled = busy || cursors.length < 2;
    next.disabled = busy || !nextCursor;
    refresh.disabled = busy;
}

function deliveryRow(delivery) {
    const row = document.createElement("tr");
    const idCell = document.createElement("td");
    const button = element("button", delivery.id.slice(0, 8));
    button.type = "button";
    button.className = "delivery-link";
    button.title = delivery.id;
    button.setAttribute("aria-label", `Inspect delivery ${delivery.id}`);
    button.setAttribute("aria-pressed", "false");
    button.addEventListener("click", () => {
        for (const other of deliveries.querySelectorAll("button")) {
            other.setAttribute("aria-pressed", String(other === button));
        }
        showDetails(delivery);
    });
    idCell.append(button);
    const statusCell = document.createElement("td");
    const badge = element("span", labels[delivery.state] ?? delivery.state);
    badge.className = "pill";
    badge.dataset.state = delivery.state;
    statusCell.append(badge);
    row.append(idCell, statusCell, element("td", delivery.attempt_count),
        element("td", formatDate(delivery.updated_at)));
    return row;
}

async function loadDeliveries(pageCursors = [null]) {
    listRequest?.abort();
    const request = new AbortController();
    listRequest = request;
    const parameters = new URLSearchParams({ limit: "25" });
    if (stateSelect.value) parameters.set("state", stateSelect.value);
    if (pageCursors.at(-1)) parameters.set("cursor", pageCursors.at(-1));

    clearDetails();
    deliveries.replaceChildren();
    byId("list-status").textContent = "Loading deliveries…";
    setPagination(true);
    try {
        const page = await requestApi(`/v1/deliveries?${parameters}`, request.signal);
        if (request.signal.aborted) return;
        cursors = pageCursors;
        nextCursor = page.nextCursor;
        deliveries.replaceChildren(...page.items.map(deliveryRow));
        const count = page.items.length;
        byId("list-status").textContent = count
            ? `Page ${cursors.length} · ${count} ${count === 1 ? "delivery" : "deliveries"}`
            : "No deliveries found.";
    } catch {
        if (request.signal.aborted) return;
        cursors = pageCursors;
        nextCursor = null;
        byId("list-status").textContent = "Couldn’t load deliveries. Try refreshing.";
    } finally {
        if (!request.signal.aborted) setPagination(false);
    }
}

function showDetails(delivery) {
    clearDetails();
    byId("detail-status").textContent = "";
    for (const [label, value] of [
        ["Delivery", delivery.id],
        ["Event", delivery.event_id],
        ["Endpoint", delivery.endpoint_id],
        ["Status", labels[delivery.state] ?? delivery.state],
        ["Next attempt", formatDate(delivery.next_attempt_at)],
        ["Last error", delivery.last_error_code ?? "—"]
    ]) {
        details.append(element("dt", label), element("dd", value));
    }
    if (delivery.replay_of_delivery_id) {
        details.append(element("dt", "Replay of"), element("dd", delivery.replay_of_delivery_id));
    }
    details.hidden = false;
    replayButton.hidden = delivery.state !== "succeeded" && delivery.state !== "dead";
    replayButton.disabled = Boolean(replayRequest);
    replayButton.onclick = () => replayDelivery(delivery.id);
    byId("attempt-section").hidden = false;
    moreAttempts.onclick = () => loadAttempts(delivery.id, attemptCursor);
    loadAttempts(delivery.id);
}

async function replayDelivery(id) {
    if (replayRequest || !window.confirm("Queue a new delivery to the same endpoint? The receiver may process it again.")) {
        return;
    }
    const request = new AbortController();
    replayRequest = request;
    replayButton.disabled = true;
    notice("");
    try {
        const queued = await requestApi(`/v1/deliveries/${encodeURIComponent(id)}/replay`, request.signal, "POST");
        if (request.signal.aborted) return;
        notice(`Replay queued. New delivery: ${queued.id}`);
        stateSelect.value = "";
        loadDeliveries();
    } catch (error) {
        if (request.signal.aborted) return;
        if (error.status === 409) {
            notice("Replay requires a finished delivery and an enabled endpoint. Refresh to check the latest status.");
        } else if (error.status === 404) {
            notice("That delivery is no longer available.");
        } else {
            notice("Couldn’t confirm the replay. Check the delivery history before trying again.");
        }
    } finally {
        if (replayRequest === request) {
            replayRequest = null;
            replayButton.disabled = false;
        }
    }
}

async function loadAttempts(id, after = null) {
    attemptRequest?.abort();
    const request = new AbortController();
    attemptRequest = request;
    const parameters = new URLSearchParams({ limit: "25" });
    if (after !== null) parameters.set("after", after);
    const status = byId("attempt-status");
    status.textContent = "Loading attempts…";
    moreAttempts.disabled = true;
    try {
        const page = await requestApi(`/v1/deliveries/${encodeURIComponent(id)}/attempts?${parameters}`, request.signal);
        if (request.signal.aborted) return;
        for (const attempt of page.items) {
            const item = document.createElement("li");
            const http = attempt.http_status == null ? "" : ` · HTTP ${attempt.http_status}`;
            item.append(element("strong", `Attempt ${attempt.attempt_no} · ${attempt.outcome ?? "In progress"}${http}`),
                element("span", `Started ${formatDate(attempt.started_at)}`));
            if (attempt.finished_at) item.append(element("span", `Finished ${formatDate(attempt.finished_at)}`));
            if (attempt.error_code) item.append(element("span", attempt.error_code));
            attempts.append(item);
        }
        attemptCursor = page.nextCursor;
        status.textContent = attempts.children.length ? "" : "No attempts yet.";
        moreAttempts.textContent = "More attempts";
        moreAttempts.hidden = attemptCursor === null;
    } catch {
        if (request.signal.aborted) return;
        status.textContent = "Couldn’t load attempts.";
        moreAttempts.textContent = "Retry loading attempts";
        moreAttempts.hidden = false;
    } finally {
        if (!request.signal.aborted) moreAttempts.disabled = false;
    }
}

byId("connect").addEventListener("submit", event => {
    event.preventDefault();
    const input = byId("api-key");
    apiKey = input.value.trim();
    if (!apiKey) return;
    input.value = "";
    connection.hidden = true;
    workspace.hidden = false;
    disconnect.hidden = false;
    notice("");
    stateSelect.focus();
    loadDeliveries();
});
disconnect.addEventListener("click", () => signOut("Disconnected."));
stateSelect.addEventListener("change", () => loadDeliveries());
refresh.addEventListener("click", () => loadDeliveries());
previous.addEventListener("click", () => loadDeliveries(cursors.slice(0, -1)));
next.addEventListener("click", () => {
    if (nextCursor) loadDeliveries([...cursors, nextCursor]);
});

clearDetails();
