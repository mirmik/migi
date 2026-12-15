// Run only from a background hook. PermissionRequest precedes automatic review.
const WebSocket = require("ws");
const path = require("node:path");
const os = require("node:os");

function checkApproval(threadId, socket, timeout = 30000) {
    return new Promise((resolve, reject) => {
        const ws = new WebSocket("ws+unix://" + socket + ":/");
        let retry;
        const deadline = setTimeout(() => finish(false), timeout);
        function finish(waiting, error) {
            clearTimeout(deadline);
            clearTimeout(retry);
            ws.terminate();
            if (error) reject(error);
            else resolve(waiting);
        }
        function send(method, params, id) {
            ws.send(JSON.stringify({method, params, id}));
        }
        function read() {
            send("thread/read", {threadId, includeTurns: false}, 2);
        }
        ws.on("error", err => finish(false, err));
        ws.on("close", () => finish(false, new Error("Codex disconnected")));
        ws.on("open", () => send("initialize", {
            clientInfo: {name: "migi_hook", version: "1"}
        }, 1));
        ws.on("message", data => {
            const {id, result, error} = JSON.parse(data);
            if (error) return finish(false, new Error("Codex RPC failed"));
            if (id === 1) {
                send("initialized", {});
                read();
            } else if (id === 2) {
                const status = result.thread.status;
                if (status.type !== "active") return finish(false);
                if (status.activeFlags.includes("waitingOnApproval")) return finish(true);
                retry = setTimeout(read, 1000);
            }
        });
    });
}

if (require.main === module) {
    const home = process.env.CODEX_HOME || path.join(os.homedir(), ".codex");
    const socket = path.join(home, "app-server-control", "app-server-control.sock");
    checkApproval(process.argv[2], socket).then(waiting => {
        process.exitCode = waiting ? 0 : 1;
    }).catch(() => { process.exitCode = 2; });
}
module.exports = checkApproval;
