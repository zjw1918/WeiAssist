// Bundles Pi (pi-agent-core + pi-ai) and the host adapter into one browser script for the app's WebView.
import { build } from "esbuild";
import { existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync } from "node:fs";

// `node build.mjs --out <dir>` (Gradle passes its generated-assets dir); default for manual runs.
const outArg = process.argv.indexOf("--out");
const out = outArg > 0 ? `${process.argv[outArg + 1]}/pi` : "../core-pi/build/generated/pi-assets/manual/pi";
const pi = JSON.parse(readFileSync("node_modules/@earendil-works/pi-agent-core/package.json", "utf8")).version;
mkdirSync(out, { recursive: true });
// Pi's Codex browser sign-in loads randomBytes only when it sees Node. Here node:crypto is our shim, so load it always.
// A Pi that words this differently fails the build, rather than the sign-in on the phone.
const codexCrypto = {
	name: "codex-crypto",
	setup(b) {
		b.onLoad({ filter: /pi-ai[\\/]dist[\\/]auth[\\/]oauth[\\/]openai-codex\.js$/ }, ({ path }) => {
			const source = readFileSync(path, "utf8");
			const guarded = /let _randomBytes = null;\s*if \(typeof process[^{]*\{\s*import\("node:crypto"\)\.then\(\(m\) => \{\s*_randomBytes = m\.randomBytes;\s*\}\);\s*\}/;
			if (!guarded.test(source)) throw new Error("Pi's openai-codex.js loads node:crypto differently now: update codexCrypto in build.mjs");
			return { contents: source.replace(guarded, 'import { randomBytes as _randomBytes } from "node:crypto";'), loader: "js" };
		});
	},
};
const result = await build({
	entryPoints: ["src/host.ts"],
	bundle: true,
	platform: "browser",
	format: "iife",
	target: "chrome100",
	minify: true,
	sourcemap: false,
	legalComments: "linked",
	metafile: true,
	plugins: [codexCrypto],
	// Pi's OAuth flows import node:http (callback server) and node:crypto (randomBytes); see src/shims.
	// standardwebhooks: only for the Anthropic SDK's webhook verification, which the app never does.
	// The last four: Node-only parts of the Bedrock adapter (see src/shims/node-only.ts).
	alias: { ...Object.fromEntries(["@smithy/node-http-handler", "@aws-sdk/credential-provider-node", "http-proxy-agent", "https-proxy-agent"].map((n) => [n, "./src/shims/node-only.ts"])), "node:http": "./src/shims/http.ts", "node:crypto": "./src/shims/crypto.ts", standardwebhooks: "./src/shims/standardwebhooks.ts" },
	define: { __PI_VERSION__: JSON.stringify(pi) },
	outfile: `${out}/host.js`,
});
writeFileSync(`${out}/index.html`, `<!doctype html><meta charset="utf-8"><title>pi-host</title><script src="host.js"></script>\n`);
const inputs = Object.keys(result.metafile.inputs);
const pkgs = [...new Set(inputs.map((i) => i.match(/node_modules\/((?:@[^/]+\/)?[^/]+)/)?.[1]).filter(Boolean))].sort();
// Every bundled package's license text ships with the app (MIT and Apache-2.0 both require it).
const licenses = pkgs.map((name) => {
	const dir = `node_modules/${name}`;
	const meta = JSON.parse(readFileSync(`${dir}/package.json`, "utf8"));
	const file = readdirSync(dir).find((f) => /^(license|licence)(\.|$)/i.test(f));
	// Pi's npm packages ship without a LICENSE file; use the copy of the upstream repo's LICENSE.
	const vendored = name.startsWith("@earendil-works/") ? "licenses/earendil-works-pi.LICENSE" : null;
	const path = file ? `${dir}/${file}` : vendored && existsSync(vendored) ? vendored : null;
	if (!path) throw new Error(`No license text for bundled package ${name}: add one to pi-host/licenses/`);
	const text = readFileSync(path, "utf8").trim();
	return `==== ${name} ${meta.version} (${meta.license}) ====\n\n${text}\n`;
});
writeFileSync(`${out}/THIRD_PARTY_LICENSES.txt`, licenses.join("\n"));
console.log(`pi ${pi} → ${out}/host.js (${(statSync(`${out}/host.js`).size / 1024).toFixed(0)} KiB)`);
console.log("packages:", pkgs.join(", "));
