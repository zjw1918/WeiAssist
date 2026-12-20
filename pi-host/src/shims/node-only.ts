// Stand-in for packages Pi's Bedrock adapter uses only under Node (proxies, AWS's config-file credentials). In the
// WebView it takes its browser path: a bearer token, over fetch.
const unavailable = (): never => {
	throw new Error("not available in the app");
};
export class NodeHttpHandler { constructor() { unavailable(); } }
export class HttpProxyAgent { constructor() { unavailable(); } }
export class HttpsProxyAgent { constructor() { unavailable(); } }
export const defaultProvider = unavailable;
