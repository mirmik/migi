const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const http = require("node:http");
const os = require("node:os");
const path = require("node:path");
const { WebSocketServer } = require("ws");
const checkApproval = require("./wait_for_approval.cjs");

async function probe(t, states) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "migi-status-"));
    const socket = path.join(dir, "control.sock");
    const server = http.createServer();
    const ws = new WebSocketServer({server});
    t.after(() => {
        ws.close();
        server.close();
        fs.rmSync(dir, {recursive: true});
    });
    ws.on("connection", client => client.on("message", data => {
        const {id, method, params} = JSON.parse(data);
        if (method === "initialized") return;
        let result = {};
        if (method !== "initialize") {
            assert.equal(method, "thread/read");
            assert.deepEqual(params, {threadId: "test", includeTurns: false});
            const flags = states.shift();
            const status = flags ? {type: "active", activeFlags: flags} : {type: "idle"};
            result = {thread: {status}};
        }
        client.send(JSON.stringify({id, result}));
    }));
    await new Promise(resolve => server.listen(socket, resolve));
    return checkApproval("test", socket, 3000);
}

test("automatic review and user input do not trigger approval", async t => {
    assert.equal(await probe(t, [["waitingOnUserInput"], null]), false);
});
test("manual prompt after review triggers approval", async t => {
    assert.equal(await probe(t, [[], ["waitingOnApproval"]]), true);
});
