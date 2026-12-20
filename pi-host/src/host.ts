// Pi host: runs Pi's Agent (pi-agent-core) and LLM + auth layer (pi-ai) inside an Android WebView.
//   Kotlin -> JS: window.PiHost.<fn>(json)   (evaluateJavascript)
//   JS -> Kotlin: PiBridge.postMessage(json) (WebViewCompat.addWebMessageListener)
// No LLM, agent or login logic lives here: this file adapts Pi's own APIs to that channel.
import "./polyfills";
import { Agent, type AgentEvent, type AgentMessage, type BeforeToolCallContext } from "@earendil-works/pi-agent-core";
import {
	clampThinkingLevel,
	getSupportedThinkingLevels,
	type AuthInteraction,
	type AuthPrompt,
	type Credential,
	type CredentialStore,
	createModels,
	type Provider,
	createProvider,
	envApiKeyAuth,
	InMemoryCredentialStore,
	isContextOverflow,
	type Model,
} from "@earendil-works/pi-ai";
import { builtinProviders } from "@earendil-works/pi-ai/providers/all";
import { bedrockProviderModule } from "@earendil-works/pi-ai/bedrock-provider";
import { setBedrockProviderModule } from "@earendil-works/pi-ai/api/bedrock-converse-stream.lazy";
import { openAICompletionsApi } from "@earendil-works/pi-ai/api/openai-completions.lazy";
import { openAIResponsesApi } from "@earendil-works/pi-ai/api/openai-responses.lazy";
import { anthropicMessagesApi } from "@earendil-works/pi-ai/api/anthropic-messages.lazy";
// Pi's catalog of models OpenAI offers to ChatGPT accounts ("Codex with a ChatGPT account").
import { OPENAI_CODEX_MODELS } from "@earendil-works/pi-ai/providers/openai-codex.models";
// Pi's public entry point for embedding its OAuth flows in a bundle (what Pi's own standalone binary
// uses). It registers Pi's real login flows, e.g. "Sign in with ChatGPT"; node:http and node:crypto,
// which those flows need, are shimmed in build.mjs.
import { registerBunOAuthFlows } from "@earendil-works/pi-ai/bun-oauth";
import { bridge, bridgeCall, settle } from "./bridge.ts";
import { fetchEvents, nativeFetch } from "./native-fetch.ts";
import { pruneOldScreens, pruneScreens } from "./phone-tools.ts";
import { cancelDetachedJobs, catalogTools, detachJobs, type LateResult, type ToolSpec } from "./catalog-tools.ts";
import { compact, estimateTokens, needsCompaction } from "./compact.ts";
import { dispatch } from "./shims/http.ts";

declare const __PI_VERSION__: string;

// Every HTTP request Pi makes (model calls, OAuth token exchange and refresh) goes through Kotlin.
globalThis.fetch = nativeFetch as typeof fetch;

registerBunOAuthFlows();
// Same for Amazon Bedrock, which Pi otherwise imports in a way no bundler follows.
setBedrockProviderModule(bedrockProviderModule);

/** Pi's in-memory store, mirrored to Kotlin (encrypted with the Android Keystore) after every write. */
class MirroredCredentialStore implements CredentialStore {
	private inner = new InMemoryCredentialStore();
	async load(saved: Record<string, Credential>) {
		for (const [id, c] of Object.entries(saved)) await this.inner.modify(id, async () => c);
	}
	private async mirror() {
		const all: Record<string, Credential> = {};
		for (const info of await this.inner.list()) {
			const c = await this.inner.read(info.providerId);
			if (c) all[info.providerId] = c;
		}
		bridge({ type: "credentials_changed", json: JSON.stringify(all) });
	}
	read: CredentialStore["read"] = (id, o) => this.inner.read(id, o);
	list: CredentialStore["list"] = (o) => this.inner.list(o);
	modify: CredentialStore["modify"] = async (id, fn, o) => {
		const r = await this.inner.modify(id, fn, o);
		await this.mirror();
		return r;
	};
	delete: CredentialStore["delete"] = async (id, o) => {
		await this.inner.delete(id, o);
		await this.mirror();
	};
}

const credentials = new MirroredCredentialStore();
const models = createModels({ credentials });
// The providers are Pi's own list, whole: a new one in Pi is offered here with the next Pi, and the app builds its
// sign-in screens from what Pi declares and asks (status(), interaction()). This only puts well-known ones first.
const FIRST = ["openai", "openai-codex", "deepseek", "opencode", "opencode-go", "anthropic", "google", "openrouter", "xai", "moonshotai", "moonshotai-cn", "mistral"];
const rank = (p: Provider) => (FIRST.indexOf(p.id) + 1 || FIRST.length + 1);
for (const p of builtinProviders().sort((a, b) => rank(a) - rank(b) || a.name.localeCompare(b.name))) models.setProvider(p.id === "azure" ? askingAzureEndpoint(p) : p);

/** Pi asks for Azure's key only and reads the resource's address from the environment, which an app doesn't have: ask for it too. */
function askingAzureEndpoint(p: Provider): Provider {
	const key = p.auth.apiKey!;
	return { ...p, auth: { ...p.auth, apiKey: { ...key, login: async (i) => {
		const c = await key.login!(i);
		const url = (await i.prompt({ type: "text", message: "Enter Azure OpenAI endpoint", placeholder: "https://my-resource.openai.azure.com" })).trim();
		if (!URL.canParse(url)) throw new Error(`Not a valid address: ${url || "(empty)"}`);
		return { ...c, env: { ...c.env, AZURE_OPENAI_BASE_URL: url } };
	} } } };
}

/**
 * Providers whose account sign-in Pi has but other apps may not offer: Anthropic allows Claude accounts in its own
 * apps only (code.claude.com/docs/en/legal-and-compliance). Their API keys are offered.
 */
const KEY_ONLY = new Set(["anthropic"]);

/** Choices in Pi's questions that need files or tools of a computer (AWS profiles, gcloud): not offered on a phone. */
const NEEDS_COMPUTER = new Set(["aws-profile", "credential-chain", "adc", "service-account"]);

/**
 * Pi's model calls, over plain HTTP streaming: the Codex API would first try a WebSocket with its own headers, which a
 * WebView can't open. Only that API reads `transport`.
 */
const streamSimple: typeof models.streamSimple = (model, context, options) => models.streamSimple(model, context, { ...options, transport: "sse" });
const completeSimple: typeof models.completeSimple = (model, context, options) => models.completeSimple(model, context, { ...options, transport: "sse" });

// ---- custom providers -------------------------------------------------------------------------------
// The user's own OpenAI-compatible endpoints (vLLM, Ollama, relays…), defined in the app and sent here
// with init and on every change. Built the way Pi builds its own providers (and its CLI's models.json).

interface CustomModelConfig {
	id: string;
	/** Tokens; 0/absent = 128K. The app fills it from the server's model list or Pi's catalog (lookupModels). */
	contextWindow?: number;
	/** Whether it reads images (phone tasks send screenshots); absent = the provider's `images`. */
	images?: boolean;
	/** Whether it thinks before answering, so it takes a reasoning effort (OpenAI's `reasoning_effort`). */
	reasoning?: boolean;
	/** The efforts the server accepts (magpie's reasoning_levels), when it says; absent = OpenAI's usual ones. */
	efforts?: string[];
	/**
	 * The format to ask it in, when its server serves it natively in another than Chat Completions (magpie's
	 * native_endpoints): its native features (Claude's thinking and caching, GPT's reasoning items) come through.
	 */
	api?: "openai-responses" | "anthropic-messages";
}

interface CustomProviderConfig {
	id: string;
	name: string;
	baseUrl: string;
	/** Model ids (older app versions) or per-model settings. */
	models: (string | CustomModelConfig)[];
	/** Default for models that don't say whether they read images. */
	images: boolean;
}

const DEFAULT_CONTEXT = 128_000;

/** Aggregators list other vendors' models under their own terms (prices, limits): a vendor's own entry wins. */
const AGGREGATORS = new Set(["openrouter", "opencode", "opencode-go", "amazon-bedrock", "azure", "baseten", "cerebras", "cloudflare-ai-gateway",
	"cloudflare-workers-ai", "fireworks", "github-copilot", "google-vertex", "groq", "huggingface", "nvidia", "radius", "together", "vercel-ai-gateway"]);

/**
 * A model id as relays tend to vary it: lowercase, no vendor prefix ("anthropic/…"), no ":free"-style tag,
 * and "." or "_" written as "-" (claude-sonnet-5.5 vs claude-sonnet-5-5).
 */
const normalizeModelId = (id: string) =>
	id.toLowerCase().replace(/^.*\//, "").replace(/:.*$/, "").replace(/^~/, "").replace(/[._]/g, "-");

const EFFORT_SUFFIX = /-(minimal|low|medium|high|xhigh|max|thinking|nothinking|no-thinking|think|reasoning)$/;

/**
 * What Pi's catalog knows about models with these ids (a relay usually passes vendors' model names
 * through): context window, whether they read images, and which catalog entry matched. Unknown ids are left out.
 */
function lookupModels(ids: string[]) {
	const builtIn = models.getProviders().filter((p) => !customIds.has(p.id));
	const ordered = [...builtIn.filter((p) => !AGGREGATORS.has(p.id)), ...builtIn.filter((p) => AGGREGATORS.has(p.id))];
	const out: Record<string, { contextWindow: number; images: boolean; reasoning: boolean; match: string }> = {};
	for (const id of ids) {
		const m = catalogModel(id);
		if (m) out[id] = { contextWindow: m.contextWindow, images: m.input.includes("image"), reasoning: !!m.reasoning, match: `${m.provider}/${m.id}` };
	}
	return out;
}

/**
 * Pi's catalog entry for a model id as a relay names it, [api]'s first when given (a vendor's own entry before an
 * aggregator's); undefined when the catalog doesn't know it.
 */
function catalogModel(id: string, api?: string): Model<any> | undefined {
	const builtIn = models.getProviders().filter((p) => !customIds.has(p.id));
	const ordered = [...builtIn.filter((p) => !AGGREGATORS.has(p.id)), ...builtIn.filter((p) => AGGREGATORS.has(p.id))];
	const find = (want: string, sameApi: boolean) => {
		for (const p of ordered) {
			const ms = models.getModels(p.id).filter((x) => !sameApi || x.api === api);
			const m = ms.find((x) => x.id === id) ?? ms.find((x) => normalizeModelId(x.id) === want);
			if (m) return m;
		}
	};
	const want = normalizeModelId(id);
	// Relays often name a reasoning-effort variant with a suffix (gemini-3.8-flash-high): same model, same window.
	for (const w of [want, want.replace(EFFORT_SUFFIX, "")]) {
		const m = (api ? find(w, true) : undefined) ?? find(w, false);
		if (m) return m;
	}
}

const customIds = new Set<string>();

/**
 * Pi's thinking levels for a server that names its efforts: each level the server takes is sent as it is, the
 * others aren't offered (null). Off is sent as "none" when the server has it; without it the model always thinks,
 * so Off isn't offered. Unknown efforts: Pi's defaults (off to high; off sends no effort, the server's default).
 */
function thinkingLevels(efforts?: string[]) {
	if (!efforts?.length) return undefined;
	const has = new Set(efforts);
	const map: Record<string, string | null> = { off: has.has("none") ? "none" : null };
	for (const level of ["minimal", "low", "medium", "high", "xhigh", "max"]) map[level] = has.has(level) ? level : null;
	return map;
}

/** Where a server takes [api] requests: Anthropic's SDK adds /v1/messages itself, so its base has no /v1. */
export function apiBaseUrl(baseUrl: string, api: string) {
	return api === "anthropic-messages" ? baseUrl.replace(/\/v1\/?$/, "") : baseUrl;
}

function customProvider(c: CustomProviderConfig) {
	return createProvider({
		id: c.id,
		name: c.name,
		baseUrl: c.baseUrl,
		auth: { apiKey: envApiKeyAuth(`${c.name} API key`, []) },
		models: c.models.map((x) => {
			const m: CustomModelConfig = typeof x === "string" ? { id: x } : x;
			const api = m.api ?? "openai-completions";
			// Asked natively: the model as Pi's catalog knows it in that format (its quirks, its output limit, its
			// thinking levels when the server names none), when it does; the server's figures win where it gives them.
			const known = m.api ? catalogModel(m.id, api) : undefined;
			const same = known?.api === api ? known : undefined;
			return {
			id: m.id,
			name: m.id,
			api,
			provider: c.id,
			baseUrl: apiBaseUrl(c.baseUrl, api),
			reasoning: !!m.reasoning || !!same?.reasoning,
			// The efforts the server names win (it knows what its route takes); else the catalog's levels.
			thinkingLevelMap: m.efforts?.length ? thinkingLevels(m.efforts) : same?.thinkingLevelMap,
			input: (m.images ?? c.images) ? (["text", "image"] as const) : (["text"] as const),
			cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
			contextWindow: m.contextWindow || same?.contextWindow || DEFAULT_CONTEXT,
			maxTokens: same?.maxTokens ?? 16_384,
			// Chat Completions: many OpenAI-compatible servers reject OpenAI's newer "developer" role and "store" field.
			compat: same ? same.compat : api === "openai-completions" ? { supportsStore: false, supportsDeveloperRole: false } : undefined,
			};
		}),
		// Each model in its own format.
		api: { "openai-completions": openAICompletionsApi(), "openai-responses": openAIResponsesApi(), "anthropic-messages": anthropicMessagesApi() },
	});
}

/** Make Pi's custom providers exactly [list]; a removed one loses its saved key too. */
async function setCustomProviders(list: CustomProviderConfig[]) {
	const keep = new Set(list.map((c) => c.id));
	for (const id of customIds) {
		if (keep.has(id)) continue;
		models.deleteProvider(id);
		await credentials.delete(id);
		customIds.delete(id);
	}
	for (const c of list) {
		models.setProvider(customProvider(c));
		customIds.add(c.id);
	}
}

let deviceId = "";
let agentName = "Pi";
let login: AbortController | undefined;
let promptSeq = 0;
const prompts = new Map<string, { resolve: (v: string) => void; reject: (e: unknown) => void }>();

// ---- auth -------------------------------------------------------------------------------------------

async function status() {
	const providers = [];
	for (const p of models.getProviders()) {
		const custom = customIds.has(p.id);
		// Pi has providers without chat models (classifiers only).
		if (!custom && models.getModels(p.id).length === 0) continue;
		const credential = await credentials.read(p.id);
		providers.push({
			id: p.id,
			name: p.name,
			// The sign-in choices are Pi's own: its OAuth (account) method and its api-key method.
			methods: [
				p.auth.oauth && !KEY_ONLY.has(p.id) && { type: "oauth", name: p.auth.oauth.name, label: p.auth.oauth.loginLabel, subscription: !!p.auth.oauth.isSubscription },
				p.auth.apiKey?.login && { type: "api_key", name: p.auth.apiKey.name },
			].filter(Boolean),
			credential: credential?.type ?? null,
			custom,
			// Only of the ones in use: all of Pi's catalog is over 1,500 models.
			models: credential || custom ? modelsFor(p.id, credential) : [],
		});
	}
	bridge({ type: "status", providers });
}

/** Ask the signed-in gateways that list each account's own models (Pi's refreshModels, e.g. Radius) for them, then report. */
async function refreshCatalogs(only?: string) {
	const ids = [];
	for (const p of models.getProviders()) if (p.refreshModels && (!only || p.id === only) && (await credentials.read(p.id))) ids.push(p.id);
	if (!ids.length) return;
	const { errors } = await models.refresh({ providers: ids });
	// Not fatal: Pi's built-in list stays.
	for (const [id, e] of errors) console.warn(`${id}: could not refresh its models: ${e.message}`);
	await status();
}

const SUBSCRIPTION_IDS = new Set(Object.values(OPENAI_CODEX_MODELS).map((m: any) => m.id));

/** The chat models this sign-in reaches: Pi's own filter (e.g. what a Copilot account has), and OpenAI's for ChatGPT sign-ins. */
function reachable(providerId: string, credential?: Credential) {
	const all = models.getModels(providerId);
	const ms = models.getProvider(providerId)?.filterModels?.(all, credential) ?? all;
	return providerId === "openai" && credential?.type === "oauth" ? ms.filter((m) => SUBSCRIPTION_IDS.has(m.id)) : ms;
}

/** The chat models of a provider, with the thinking levels Pi says each one supports. */
function modelsFor(providerId: string, credential?: Credential) {
	return reachable(providerId, credential)
		.map((m) => ({
			id: m.id,
			name: m.name,
			thinkingLevels: getSupportedThinkingLevels(m),
			contextWindow: m.contextWindow,
			input: m.input,
		}));
}

const interaction = (signal: AbortSignal): AuthInteraction => ({
	signal,
	notify: (event) => bridge({ type: "auth_event", event }),
	prompt: (asked: AuthPrompt) =>
		new Promise<string>((resolve, reject) => {
			const p = asked.type === "select" ? { ...asked, options: asked.options.filter((o) => !NEEDS_COMPUTER.has(o.id)) } : asked;
			// One choice left is no question.
			if (p.type === "select" && p.options.length === 1) return resolve(p.options[0].id);
			const id = `p${++promptSeq}`;
			prompts.set(id, { resolve, reject });
			const { signal: promptSignal, ...shown } = p;
			bridge({ type: "auth_prompt", id, prompt: shown });
			const cancel = () => {
				if (!prompts.delete(id)) return;
				bridge({ type: "auth_prompt_closed", id });
				reject(new Error("Prompt cancelled"));
			};
			promptSignal?.addEventListener("abort", cancel, { once: true });
			signal.addEventListener("abort", cancel, { once: true });
		}),
});

async function startLogin(provider: string, type: "oauth" | "api_key") {
	if (type === "oauth" && KEY_ONLY.has(provider)) throw new Error(`Account sign-in to ${provider} is not offered here`);
	login?.abort();
	const controller = new AbortController();
	login = controller;
	try {
		const c = await models.login(provider, type, interaction(controller.signal), { getDeviceId: () => deviceId, agentName });
		// First the provider's models: the app picks one as soon as the sign-in is done.
		await status();
		bridge({ type: "login_done", provider, credential: c.type });
		void refreshCatalogs(provider);
	} catch (e: any) {
		bridge({ type: "login_failed", provider, message: controller.signal.aborted ? "cancelled" : String(e?.message ?? e) });
		await status();
	} finally {
		if (login === controller) login = undefined;
	}
}

// ---- sessions ---------------------------------------------------------------------------------------
// Every session is its own Pi Agent with its own transcript and phone tools, so sessions run side by
// side in this one runtime (one WebView for all of them keeps memory flat). Every message to Kotlin
// about a session carries its id.

/**
 * tools: "phone" (operate the phone), "supervisor" (manage the other sessions), or none (chat). `phone: true` = "phone".
 * bash: false = no Linux commands either (a chat that can only talk, e.g. from a messaging app the user restricted).
 * channel: the messaging app the user talks from ("telegram"): the prompt says so, and with bash it may native_send_file.
 */
type Config = {
	session: string; provider: string; modelId: string; thinkingLevel?: string; baseUrl?: string; systemPrompt?: string;
	tools?: "phone" | "supervisor"; phone?: boolean; bash?: boolean; channel?: string; messages?: AgentMessage[];
	/** The session's tools, from the app's catalog (Kotlin ToolCatalog). */
	toolSpecs?: ToolSpec[];
};

interface Session {
	id: string;
	agent: Agent;
	phone: boolean;
	running: boolean;
	/** The run was started by a background command's result, not by the app: a message may overtake it. */
	selfStarted?: boolean;
	/** Between turns, no compaction before the conversation has this many messages. */
	compactAgainAt?: number;
}

const sessions = new Map<string, Session>();
/** Compactions in a row that may fail to make room before the run gives up. */
const MAX_COMPACT_RETRIES = 2;
/** Messages that must come before compacting between turns again: when it can't get below the limit, not every turn. */
const COMPACT_GAP = 6;
/** Sessions whose user asked to be read now (hurry): tool calls not started yet wait until the model has read it. */
const hurried = new Set<string>();

const need = (id: string) => {
	const s = sessions.get(id);
	if (!s) throw new Error(`no session ${id}; configure it first`);
	return s;
};

// Pi events carry whole message objects; forward a compact form that Kotlin can render and log.
function forward(session: string, event: AgentEvent) {
	const send = (m: Record<string, unknown>) => bridge({ ...m, session });
	switch (event.type) {
		case "message_update": {
			const e = event.assistantMessageEvent;
			if (e.type === "text_delta") send({ type: "text_delta", delta: e.delta });
			// The model's reasoning, live (providers that hide it still send start/end: the page times it).
			else if (e.type === "thinking_start") send({ type: "thinking_start" });
			else if (e.type === "thinking_delta") send({ type: "thinking_delta", delta: e.delta });
			else if (e.type === "thinking_end") send({ type: "thinking_end", text: e.content });
			break;
		}
		case "message_end": {
			const m = event.message as any;
			if (m.role === "assistant") {
				const text = (m.content ?? []).filter((c: any) => c.type === "text").map((c: any) => c.text).join("");
				send({
					type: "assistant_end", text, model: m.model, provider: m.provider, api: m.api,
					stopReason: m.stopReason, errorMessage: m.errorMessage, usage: m.usage,
				});
			} else {
				// A user message's text: Kotlin marks a steered message as delivered when Pi takes it.
				const text = m.role === "user"
					? typedText(m.content)
					: undefined;
				send({ type: "message_end", role: m.role, text });
				// The user's message is in the transcript now: save, so a crash before the turn ends keeps it.
				if (m.role === "user") saveTranscript(session);
			}
			break;
		}
		case "tool_execution_start":
			send({ type: "tool_start", tool: event.toolName, args: event.args });
			break;
		case "tool_execution_end": {
			const r = (event as any).result;
			const out = (r?.content ?? []).filter((c: any) => c.type === "text").map((c: any) => c.text).join("");
			// The page shows the first line; `screen` counts the elements of a screen in the result (actions
			// return the screen they leave), so a step can say it read one without the app keeping it.
			const screen = /^app: /m.test(out) ? (out.match(/^\[\d+\]/gm)?.length ?? 0) : 0;
			send({ type: "tool_end", tool: event.toolName, isError: !!(event as any).isError, output: out.slice(0, 300), screen });
			break;
		}
		case "turn_end":
			hurried.delete(session); // the model reads what the user wrote next
			send({ type: "turn_end" });
			saveTranscript(session);
			break;
		default:
			send({ type: event.type });
	}
}

/**
 * The session's transcript for Kotlin to save, small enough to write after every turn: screenshots
 * become a note, and screen reads older than the latest two become a note (as the model already sees
 * them, see pruneOldScreens). Restoring it gives Pi the same conversation the model was having.
 */
export function savableTranscript(messages: AgentMessage[]) {
	return pruneScreens(messages, 2).flatMap((m: any) => {
		if (m.role === "system") return [];
		if (!Array.isArray(m.content) || !m.content.some((c: any) => c.type === "image")) return m;
		return { ...m, content: m.content.map((c: any) => (c.type === "image" ? { type: "text", text: "[screenshot not kept]" } : c)) };
	});
}

function saveTranscript(id: string) {
	const s = sessions.get(id);
	if (s) bridge({ type: "transcript", session: id, messages: savableTranscript(s.agent.state.messages) });
}

/**
 * Before every tool call, Kotlin's "before_tool" (the same for every AI core): it waits while the session is
 * paused, and for a phone session runs its safety checks (risky taps need the user's OK, the step limit).
 * It answers null to go on, or why the call is blocked (the supervisor's limits are there too).
 */
const beforeToolCall = (s: Session) => async (ctx: BeforeToolCallContext) => {
	if (hurried.has(s.id)) return { block: true, reason: "Not run: the user just sent you a message. Read it first; call this again if it is still needed." };
	const verdict = await bridgeCall("before_tool", { session: s.id, call: ctx.toolCall.id, tool: ctx.toolCall.name, args: ctx.args });
	if (verdict?.block) return { block: true, terminate: verdict.terminate !== false, reason: String(verdict.reason ?? "Blocked by the app.") };
	return undefined;
};

async function configure(cfg: Config) {
	const found = models.getModel(cfg.provider, cfg.modelId);
	if (!found) throw new Error(`Pi has no model ${cfg.provider}/${cfg.modelId}`);
	const prev = sessions.get(cfg.session);
	prev?.agent.abort();
	// baseUrl override exists only so a local mock server can show exactly what Pi sends.
	const model: Model<any> = cfg.baseUrl ? { ...found, baseUrl: cfg.baseUrl } : found;
	// Pi maps the level onto what this model supports (e.g. "max" → the highest it has).
	const thinkingLevel = clampThinkingLevel(model, (cfg.thinkingLevel ?? "off") as any);
	const tools = cfg.tools ?? (cfg.phone ? "phone" : undefined);
	// Phone sessions prune old screens from the context; tools and prompt are the app's.
	const phone = tools === "phone";
	// The conversation goes on across a change of model or tools; a saved one is restored as given.
	// System messages are left out: Pi puts the current system prompt and tools in front (initialState).
	const history = (cfg.messages ?? prev?.agent.state.messages ?? []).filter((m: any) => m.role !== "system");
	const session: Session = { id: cfg.session, agent: undefined as unknown as Agent, phone, running: false };
	session.agent = new Agent({
		initialState: {
			messages: history,
			// The app's prompt (its prompts, the same for every AI core: Kotlin's Prompts); a bare one if it sent none.
			systemPrompt: (cfg.systemPrompt ?? `You are a helpful assistant on the user's Android phone, working in the ${agentName} app. Reply in the user's language.\n${agentName} is the app, not you: asked who or which model you are, answer as the AI model you really are.`) + `\n\n${MID_TASK_NOTE}`,
			model,
			thinkingLevel: thinkingLevel as any,
			// Exactly the tools the app chose for this session (phone, bash, native_send_file or the supervisor's).
			tools: catalogTools(cfg.session, cfg.toolSpecs ?? [], (r) => deliverLate(cfg.session, r)),
		},
		// Forwarded to providers for routing and prompt caching (OpenCode requires it as x-opencode-session).
		sessionId: cfg.session,
		// Pi's hook: Kotlin's before_tool (pause gate, risky taps wait for the user's OK).
		beforeToolCall: beforeToolCall(session),
		// Pi's hook to shape the context per model call: drop old screens (see pruneOldScreens).
		transformContext: phone ? pruneOldScreens : undefined,
		// A long run stays inside the context window, without waiting for a provider to refuse it.
		prepareNextTurnWithContext: compactBetweenTurns(session),
		// Pi resolves auth per request from the credential store (api key, or ChatGPT token refreshed as needed).
		streamFn: streamSimple,
	});
	session.agent.subscribe((e) => forward(cfg.session, e));
	sessions.set(cfg.session, session);
	const auth = await credentials.read(cfg.provider);
	bridge({ type: "configured", session: cfg.session, provider: model.provider, model: model.id, api: model.api, baseUrl: model.baseUrl, auth: auth?.type ?? null, thinkingLevel, messages: history.length,
		// How full the context is (the app's ring): the window, and the restored conversation's size (an estimate).
		contextWindow: model.contextWindow, ...(history.length ? { contextTokens: estimateTokens(history) } : {}) });
}

/** Content blocks the app attaches to a message (Kotlin Attachments.content): text, or image. */
type Block = { type: "text"; text: string } | { type: "image"; data: string; mimeType: string };

/**
 * The user's message: typed [text], then attached files. A model that can't read images gets a note
 * in place of each image, so it can say so instead of failing.
 */
function userMessage(s: Session, text: string, attached: Block[] = []): AgentMessage {
	const images = s.agent.state.model.input.includes("image");
	const content: Block[] = [];
	if (text) content.push({ type: "text", text });
	for (const b of attached) {
		if (b.type === "image" && !images) content.push({ type: "text", text: "<attachment>(an image: the model in use can't see images; tell the user to pick one that can)</attachment>" });
		else content.push(b);
	}
	if (content.length === 0) content.push({ type: "text", text: "(empty message)" });
	return { role: "user", content, timestamp: Date.now() } as AgentMessage;
}

/** What the user typed in a user message: its text blocks, without the attached files (see userMessage). */
const typedText = (content: any) =>
	typeof content === "string" ? content
		: (content ?? []).filter((c: any) => c.type === "text" && !c.text.startsWith("<attachment")).map((c: any) => c.text).join("");

async function prompt(id: string, text: string, attached?: Block[]) {
	const s = need(id);
	// A background command's result started a run just before this message came: the message joins it.
	if (s.running && s.selfStarted) { s.agent.steer(userMessage(s, text, attached)); return; }
	if (s.running) throw new Error("this session is already working");
	await run(s, () => (attached?.length ? s.agent.prompt(userMessage(s, text, attached)) : s.agent.prompt(text)));
}

/** One run of the session's agent: [start] gives it its first message, then it goes on until nothing is left to do. */
async function run(s: Session, start: () => Promise<void>) {
	const id = s.id;
	s.running = true;
	try {
		if (needsCompaction(s.agent.state.messages, s.agent.state.model.contextWindow)) await compactSession(s);
		await start();
		// A long task outgrows the model again and again: compact and go on each time, unless compacting doesn't help.
		let compactedAt = -1;
		let retries = 0;
		for (;;) {
			// Pi takes steered messages after each turn, also the last one; one that came in as the run was
			// ending is still queued: go on with it, so nothing the user typed is left behind.
			while (s.agent.hasQueuedMessages()) await s.agent.continue();
			if (!overflowed(s)) break;
			// Only the failed reply since the last compaction: no step fitted.
			retries = s.agent.state.messages.length <= compactedAt + 1 ? retries + 1 : 0;
			if (retries >= MAX_COMPACT_RETRIES || !(await compactSession(s, true))) break;
			compactedAt = s.agent.state.messages.length;
			await s.agent.continue();
		}
	} finally {
		s.running = false;
		s.selfStarted = false;
		hurried.delete(id);
		saveTranscript(id);
		bridge({ type: "idle", session: id });
	}
}

/** Pi's hook before each next turn of a run: the conversation is near the window, so compact it now. */
const compactBetweenTurns = (s: Session) => async ({ context }: any) => {
	const messages = s.agent.state.messages;
	if (messages.length < (s.compactAgainAt ?? 0) || !needsCompaction(messages, s.agent.state.model.contextWindow)) return undefined;
	const done = await compactSession(s, false, true);
	s.compactAgainAt = s.agent.state.messages.length + COMPACT_GAP;
	return done ? { context: { ...context, messages: s.agent.state.messages.slice() } } : undefined;
};

function overflowed(s: Session) {
	const last: any = s.agent.state.messages.at(-1);
	return last?.role === "assistant" && last.stopReason === "error" && isContextOverflow(last, s.agent.state.model.contextWindow);
}

/**
 * Replace the older part of the session's conversation with a summary (see compact.ts). [dropFailed]: the
 * last message is a reply that failed because the context was too long; it goes. False if nothing changed.
 */
async function compactSession(s: Session, dropFailed = false, midRun = dropFailed): Promise<boolean> {
	const before = s.agent.state.messages;
	const messages = dropFailed ? before.slice(0, -1) : before;
	// After a failed reply the task under way is kept word for word; before a new task all may be summarised.
	const after = await compact(messages, s.agent.state.model, completeSimple, midRun).catch((e) => {
		console.warn(`compaction failed for ${s.id}: ${e}`);
		return null;
	});
	if (!after) return false;
	s.agent.state.messages = after;
	bridge({ type: "compacted", session: s.id, before: before.length, after: after.length, contextTokens: estimateTokens(after) });
	saveTranscript(s.id);
	return true;
}

/**
 * The user's message to a session that is working: Pi adds it to the conversation after the current
 * turn (Agent.steer), so the model reads it before its next step. If the run has already ended,
 * Kotlin is told (steer_late) and sends it as a new message.
 */
function steer(id: string, text: string, attached?: Block[]) {
	const s = sessions.get(id);
	if (!s?.running) {
		// Kotlin still has the attachments (on its queued message) and sends them with the text.
		bridge({ type: "steer_late", session: id, text });
		return;
	}
	s.agent.steer(userMessage(s, text, attached));
}

/**
 * The user wants what they queued read now, not after the current step: commands still running go on in the
 * background, and tool calls the model is only now asking for wait until it has read the message.
 */
function hurry(id: string) {
	const s = sessions.get(id);
	if (!s?.running || !s.agent.hasQueuedMessages()) return;
	hurried.add(id);
	detachJobs(id);
}

/** The card for a command that went on in the background and has ended. */
const BACKGROUND_COMMAND = "background-command";

/** Pi only: the user can write while it works (Agent.steer) and wants to know the message landed. */
const MID_TASK_NOTE = "A user message can arrive while you are working, after a tool result. When one does, begin your next reply with one short sentence, in the user's language, saying what you will change because of it, or why nothing changes. Then carry on with the work. Don't do this for automatic notices such as <background-result>.";

/**
 * A command that went on in the background has ended: the model is told at its next step, or, if it has stopped
 * working, this starts a new run (Kotlin sees a run the core started by itself).
 */
function deliverLate(id: string, r: LateResult) {
	const s = sessions.get(id);
	if (!s) return;
	bridge({ type: "trigger", session: id, source: BACKGROUND_COMMAND, call: r.call, text: `${r.command.slice(0, 500)}\n\n${r.text.split("\n", 1)[0]}` });
	const text = `<background-result tool="${r.tool}">\nAn automatic notice, not from the user: this command, which you left running in the background, has ended.\nCommand: ${r.command.slice(0, 500)}\n${r.isError ? "It failed.\n" : ""}${r.text}\n</background-result>`;
	const message = { role: "user", content: [{ type: "text", text }], timestamp: Date.now() } as AgentMessage;
	if (s.running) { s.agent.steer(message); return; }
	s.selfStarted = true;
	guard("late", () => run(s, () => s.agent.prompt(message)), id);
}

/** Stop: drop what the user queued too, so the run doesn't go on with it, and end what went on in the background. */
function abort(id: string) {
	const s = sessions.get(id);
	if (!s) return;
	hurried.delete(id);
	cancelDetachedJobs(id);
	s.agent.clearAllQueues();
	s.agent.abort();
}

function dispose(id: string) {
	const s = sessions.get(id);
	if (!s) return;
	cancelDetachedJobs(id);
	hurried.delete(id);
	s.agent.abort();
	sessions.delete(id);
}

// ---- entry points for Kotlin ----------------------------------------------------------------------

function guard(id: string, fn: () => Promise<void>, session?: string) {
	fn().catch((e) => bridge({ type: "error", id, session, message: String(e?.message ?? e) }));
}
const arg = (json: string) => JSON.parse(json);

// ---- other AI cores -------------------------------------------------------------------------------
// Another AI core (DeepSeek Harness) uses the providers set up here, through the app's key proxy: it gets
// them as routes, and the proxy asks for a provider's current key (a sign-in's token, refreshed by Pi) per request.

/**
 * OpenAI Codex for another core: its endpoint speaks the Responses format, so it is a Responses route. (The other core's
 * own Codex adapter reads the account from the token, which the key proxy hides; here the proxy adds the account.)
 */
const CODEX = "openai-codex";
const CODEX_RESPONSES = "https://chatgpt.com/backend-api/codex";

/** The formats another core's routes speak, with one fixed address and one key; providers needing more are Pi's only. */
const ROUTE_APIS = new Set(["openai-responses", "openai-completions", "anthropic-messages", "google-generative-ai", "mistral-conversations"]);

/** The providers usable now (signed in, or custom with a key), each with its models, as routes for another core. */
async function coreRoutes() {
	const routes = [];
	for (const p of models.getProviders()) {
		const credential = await credentials.read(p.id);
		if (!credential) continue;
		// (A "{…}" address is filled in by Pi's own adapter, e.g. Cloudflare's account.)
		const ms = reachable(p.id, credential).filter((m) => p.id === CODEX || customIds.has(p.id) || (ROUTE_APIS.has(m.api) && m.baseUrl && !m.baseUrl.includes("{")));
		if (ms.length === 0) continue;
		const custom = customIds.has(p.id);
		const codex = p.id === CODEX;
		// One route per format (another core's route speaks one): the first keeps the provider's id, the others are
		// "<id>--<api>" (see routeOf).
		const apis = [...new Set(ms.map((m: any) => m.api))];
		for (const api of apis) routes.push({
			id: api === apis[0] ? p.id : `${p.id}--${api}`,
			name: p.name,
			api: codex ? "openai-responses" : api,
			baseUrl: codex ? CODEX_RESPONSES : (ms.find((m: any) => m.api === api)?.baseUrl ?? null),
			models: ms.filter((m: any) => m.api === api).map((m: any) => ({
				id: m.id,
				name: m.name,
				contextWindow: m.contextWindow,
				maxTokens: m.maxTokens,
				input: [...m.input],
				// A custom server's Chat Completions quirks (no "developer" role…); a catalog model's are known to the other
				// core too, and its other formats' compat is Pi's own vocabulary, which the other core may not take.
				...(custom && m.compat && api === "openai-completions" ? { compat: m.compat } : {}),
				// And whether it thinks, with each level's spelling: the other core has no catalog entry to know it from.
				...(custom || codex ? { reasoningEfforts: reasoningEfforts(m) } : {}),
			})),
		});
	}
	return routes;
}

/**
 * A model's thinking levels as another core declares them (dsh's llm-pi-ai `reasoningEfforts`): each level it offers
 * and the value sent for it; Off with null when off sends no effort. False: it doesn't think.
 */
function reasoningEfforts(m: any): false | Record<string, string | null> {
	if (!m.reasoning) return false;
	const out: Record<string, string | null> = {};
	for (const level of getSupportedThinkingLevels(m)) {
		const wire = m.thinkingLevelMap?.[level];
		out[level] = level === "off" ? (typeof wire === "string" ? wire : null) : (wire ?? level);
	}
	return out;
}

/**
 * A route's current auth for a request: its provider's key (a sign-in's token, refreshed if due), headers and the
 * endpoint of the route's format ("<provider>--<api>": see coreRoutes).
 */
async function providerAuth(route: string) {
	const [id, api] = route.split("--");
	const p: any = models.getProvider(id);
	if (!p) return null;
	const r = await models.getAuth(id);
	if (!r) return null;
	if (id === CODEX) {
		const c: any = await credentials.read(id);
		return { apiKey: r.auth.apiKey ?? null, headers: { "chatgpt-account-id": c?.accountId ?? "", originator: "pi", "OpenAI-Beta": "responses=experimental" }, baseUrl: CODEX_RESPONSES };
	}
	const ms = models.getModels(id);
	return {
		apiKey: r.auth.apiKey ?? null,
		headers: r.auth.headers ?? {},
		baseUrl: r.auth.baseUrl ?? (api ? ms.find((m) => m.api === api)?.baseUrl : undefined) ?? p.baseUrl ?? ms[0]?.baseUrl ?? null,
	};
}

const queries: Record<string, (a: any) => Promise<unknown>> = {
	coreRoutes: () => coreRoutes(),
	providerAuth: (a) => providerAuth(a.provider),
	/** The app's custom providers changed; `key` (optional) is a new API key for `provider`. */
	setCustomProviders: async (a) => {
		await setCustomProviders(a.providers ?? []);
		if (a.provider && a.key) await credentials.modify(a.provider, async () => ({ type: "api_key", key: a.key }));
		await status();
	},
};

(globalThis as any).PiHost = {
	/** An asynchronous question from Kotlin: answered with query_result {id, ok, value}. */
	query: (json: string) => {
		const a = arg(json);
		const f = queries[a.fn];
		(f ? f(a.args ?? {}) : Promise.reject(new Error(`no query ${a.fn}`))).then(
			(value) => bridge({ type: "query_result", id: a.id, ok: true, value: value ?? null }),
			(e) => bridge({ type: "query_result", id: a.id, ok: false, value: { message: e instanceof Error ? e.message : String(e) } }),
		);
	},
	init: (json: string) =>
		guard("init", async () => {
			const a = arg(json);
			deviceId = a.deviceId;
			agentName = a.agentName ?? agentName;
			if (a.credentials) await credentials.load(JSON.parse(a.credentials));
			// Before the first status, so a custom provider in use is still there when Kotlin picks one.
			await setCustomProviders(a.customProviders ?? []);
			await status();
			void refreshCatalogs();
		}),
	status: () => guard("status", status),
	/** Synchronous, for evaluateJavascript's result: Pi's catalog entries for these model ids (see lookupModels). */
	lookupModels: (json: string) => JSON.stringify(lookupModels(arg(json).ids ?? [])),
	login: (json: string) => guard("login", () => startLogin(arg(json).provider, arg(json).type)),
	cancelLogin: () => login?.abort(),
	answer: (json: string) => {
		const a = arg(json);
		const p = prompts.get(a.id);
		if (!p) return;
		prompts.delete(a.id);
		a.cancel ? p.reject(new Error("cancelled")) : p.resolve(a.value);
	},
	logout: (json: string) => guard("logout", async () => { await models.logout(arg(json).provider); await status(); }),
	configure: (json: string) => { const a = arg(json); guard("configure", () => configure(a), a.session); },
	prompt: (json: string) => { const a = arg(json); guard("prompt", () => prompt(a.session, a.text, a.content), a.session); },
	steer: (json: string) => { const a = arg(json); guard("steer", async () => steer(a.session, a.text, a.content), a.session); },
	hurry: (json: string) => hurry(arg(json).session),
	late: (json: string) => { const a = arg(json); deliverLate(a.session, { call: a.call, tool: "bash", command: a.command ?? "", text: a.text, isError: false }); },
	abort: (json: string) => abort(arg(json).session),
	dispose: (json: string) => dispose(arg(json).session),
	/** Sessions alive in this runtime (after a renderer restart this is empty: Kotlin reconfigures). */
	sessions: () => bridge({ type: "sessions", ids: [...sessions.keys()], running: [...sessions.values()].filter((s) => s.running).map((s) => s.id) }),
	reply: (json: string) => { const a = arg(json); settle(a.id, a.ok, a.value); },
	fetchHead: (json: string) => { const a = arg(json); fetchEvents.head(a.id, a.status, a.statusText, a.headers); },
	fetchChunk: (id: string, b64: string) => fetchEvents.chunk(id, b64),
	fetchEnd: (id: string) => fetchEvents.end(id),
	fetchError: (id: string, message: string) => fetchEvents.error(id, message),
	http: (json: string) => { const a = arg(json); dispatch(a.port, a.id, a.url, a.method); },
};
bridge({ type: "ready", pi: __PI_VERSION__, userAgent: navigator.userAgent });
