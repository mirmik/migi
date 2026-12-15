// Use Node's built-in Ed25519 provider on both Linux and Windows.
const crypto = require("node:crypto");
const fs = require("node:fs");
const [operation, publicPath, other] = process.argv.slice(2);

function main() {
    if (operation === "create") {
        if (fs.existsSync(publicPath) || fs.existsSync(other)) {
            throw Error("Refusing to overwrite an existing plugin signing key");
        }
        const {publicKey, privateKey} = crypto.generateKeyPairSync("ed25519");
        const options = {flag: "wx", mode: 0o600};
        fs.writeFileSync(other, privateKey.export({format: "pem", type: "pkcs8"}), options);
        fs.writeFileSync(publicPath, publicKey.export({format: "pem", type: "spki"}), options);
        return;
    }
    const key = crypto.createPublicKey(fs.readFileSync(publicPath));
    if (key.asymmetricKeyType !== "ed25519") throw Error("Expected an Ed25519 public key");
    const message = fs.readFileSync(0);
    if (operation === "verify") {
        if (!crypto.verify(null, message, key, Buffer.from(other, "base64"))) {
            throw Error("Migi plugin signature verification failed");
        }
    } else if (operation === "sign") {
        const privateKey = crypto.createPrivateKey(fs.readFileSync(other));
        if (!key.equals(crypto.createPublicKey(privateKey))) {
            throw Error("Signing key does not match the pinned public key");
        }
        process.stdout.write(crypto.sign(null, message, privateKey).toString("base64"));
    } else {
        throw Error("Unknown signature operation");
    }
}
try {
    main();
} catch (error) {
    console.error(error.message);
    process.exitCode = 1;
}
