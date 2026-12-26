#!/data/data/com.termux/files/usr/bin/bash
# Written by wei; changes are lost.
# agent KIND [arguments]: starts a coding agent in this pane, and installs it first if it isn't there. The install happens
# here, in the pane, so the user sees it and can answer it. Agents are installed as their makers publish them.
set -o pipefail
kind="$1"; shift
say() { printf '\033[1;36m%s\033[0m\n' "$*"; }
die() { printf '\033[1;31m%s\033[0m\n' "$*"; exit 1; }
# How to work with the other panes. As a file, not as text: an agent tells wei how to continue its conversation
# (OSC 7577) by its command line, and one with line breaks, or a long one, can't be told.
guide="$WEI_HOME/guide.md"
# The phone's own tools, for this launch only: each agent takes them as an MCP server (phone.go). WeiAssist checks every
# call and asks the user before Send, Pay or Delete, so the agent itself needs no permission for each tap.
phone="{\"command\":\"$WEI_HOME/bin/wei\",\"args\":[\"mcp\",\"$WEI_PANE\"],\"env\":{\"WEI_HOME\":\"$WEI_HOME\"}"

# ---- in Ubuntu ----
if [ "$WEI_INSIDE" = 1 ]; then
	unset WEI_INSIDE
	export PATH="$WEI_HOME/bin:/root/.local/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
	miss=; for t in curl git rg xz; do command -v $t > /dev/null || miss=1; done
	if [ -n "$miss" ]; then
		say "Installing curl, git and ripgrep in Ubuntu…"
		export DEBIAN_FRONTEND=noninteractive
		apt-get update -y && apt-get install -y curl ca-certificates git ripgrep xz-utils || die "Ubuntu could not install them."
	fi
	case "$kind" in
	claude)
		if [ ! -x /root/.local/bin/claude ]; then
			say "Installing Claude Code with Anthropic's installer…"
			curl -fsSL https://claude.ai/install.sh | bash || die "Claude Code could not be installed."
		fi
		# It doesn't tell how it can be continued, so its conversation gets an id here, and wei is told (OSC 7577).
		if [ "$1" = --resume ]; then
			ls /root/.claude/projects/*/"$2.jsonl" > /dev/null 2>&1 || set -- --session-id "$2" # nothing was said in it yet
		else
			id="$(cat /proc/sys/kernel/random/uuid)"; set -- --session-id "$id" "$@"
			b() { printf %s "$1" | base64 -w0; }
			body="pid=$$:time=$(date +%s):argv=$(b claude),$(b --resume),$(b "$id")"
			printf '\033]7577;%s:mac=%s\033\\' "$body" "$(printf '%s:%s' "$body" "$OSC7577_TOKEN" | sha256sum | cut -c1-64)"
		fi
		unset OSC7577_TOKEN
		# Talking to the other panes needs no permission each time; starting and ending them does, like everything else.
		exec claude --append-system-prompt-file "$guide" --mcp-config "{\"mcpServers\":{\"phone\":$phone}}}" --settings '{"permissions":{"allow":["mcp__phone","Bash(wei ls:*)","Bash(wei ask:*)","Bash(wei send:*)","Bash(wei reply:*)","Bash(wei read:*)","Bash(wei wait:*)"]}}' "$@" ;;
	shell) exec bash -l ;;
	esac
	die "Unknown agent: $kind"
fi

# ---- in Termux ----
export PATH="$WEI_HOME/bin:$PATH"
packages() { # Termux packages, without questions
	o=(-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold)
	say "Installing $* in Termux…"
	# A Termux that is behind must be upgraded first, or new packages don't fit its libraries.
	pkg install -y "${o[@]}" "$@" || { pkg upgrade -y "${o[@]}" && pkg install -y "${o[@]}" "$@"; }
}
npm_agent() { # name, package, npm's options…; the one the user has in Termux already is used as it is
	n="$1"; p="$2"; shift 2
	{ command -v node > /dev/null && command -v npm > /dev/null; } || packages nodejs-lts || die "Termux could not install Node."
	say "Installing $p…"
	mkdir -p "$WEI_HOME/npm/$n/lib"
	curl -fsS -o /dev/null --connect-timeout 10 https://registry.npmjs.org/-/ping || set -- "$@" --registry=https://registry.npmmirror.com
	npm i -g --prefix "$WEI_HOME/npm/$n" --no-fund --no-audit "$@" "$p" || die "$p could not be installed."
}
case "$kind" in
agy)
	if [ ! -x "$HOME/.local/bin/agy" ]; then
		say "Installing Antigravity with Google's installer…"
		command -v tar > /dev/null || packages tar || die "Termux could not install tar."
		curl -fsSL --connect-timeout 30 https://antigravity.google/cli/install.sh | bash || die "Antigravity could not be installed."
		[ -x "$HOME/.local/bin/agy" ] || die "Antigravity's program is missing after its installation."
	fi
	# It reads skills from the folders it is given, for this launch only.
	d="$WEI_HOME/agy/$WEI_PANE/.agents"; s="$d/skills/wei"; mkdir -p "$s"
	# It starts the phone's tools with its first turn, which goes to the model without them; the next turn has them.
	printf -- '---\nname: wei\ndescription: Work with the other agents in this workspace, and use this phone. Read it first whenever you are asked to message, ask, start or work with another agent, or get a message from one, and when something is to be done or looked at in an app on this phone (Chrome, a game) and you have no mcp_phone_native_ tools.\n---\n%s\n\n%s\n' "$(cat "$guide")" \
		'Your phone tools are called mcp_phone_native_…. They are missing in the first turn after you start, and there from the next one on. So if you need them and have none, do not ask the phone assistant and do not look for another way: call schedule with DurationSeconds 8 (it must not run out before your turn ends) and the Prompt "The phone tools are here now: go on with the task", and end your turn at once with one short line. If they are still missing then, do the same once more; after that, the user has not allowed them.' > "$s/SKILL.md"
	printf '{"mcpServers":{"phone":%s,"timeoutSeconds":3600}}}\n' "$phone" > "$d/mcp_config.json"
	exec "$HOME/.local/bin/agy" --add-dir "${d%/.agents}" "$@" ;;
pi)
	if ! command -v pi > /dev/null; then
		b="$WEI_HOME/npm/pi/bin/pi"
		[ -e "$b" ] || npm_agent pi @earendil-works/pi-coding-agent
		set -- "$b" "$@"
	else set -- "$(command -v pi)" "$@"; fi
	p="$1"; shift
	printf 'export default (pi) => { pi.registerMcpServer?.("phone", %s,"timeout":3600,"exposure":"deferred","description":"Operate the apps of this phone: open, read the screen, tap, type, play"}); };\n' "$phone" > "$WEI_HOME/pi-phone-$WEI_PANE.js"
	# Through node: its first line names /usr/bin/env, which Android doesn't have.
	exec node "$(realpath "$p")" --append-system-prompt "$guide" -e "$WEI_HOME/pi-phone-$WEI_PANE.js" "$@" ;;
codex)
	find_codex() { find "$WEI_HOME/npm/codex" -path '*linux-musl/bin/codex' -type f 2> /dev/null | head -1; }
	c="$(find_codex)"
	if [ -z "$c" ]; then
		# npm would leave out the program itself: Node calls this system android, and Codex is published for linux.
		npm_agent codex @openai/codex --os=linux --cpu=arm64
		c="$(find_codex)"
	fi
	[ -n "$c" ] || die "Codex's program is missing after its installation."
	command -v proot > /dev/null || packages proot || die "Termux could not install proot."
	about="You run in a WeiAssist workspace on an Android phone, beside other coding agents. Run \`wei guide\` before you message, ask or start one, or answer one."
	conf="${CODEX_HOME:-$HOME/.codex}/config.toml"
	if grep -qsE '^[[:space:]]*(sandbox_mode|approval_policy|approvals_reviewer|default_permissions)[[:space:]]*=' "$conf"; then
		# The user has settled it in Codex's own settings: those win. A sandbox can't work here, so a command in it fails and
		# Codex has to ask before it runs one without; by default it turns such requests down itself, unseen.
		about="$about The sandbox does not work on this phone: a command in it fails with an error about bubblewrap. So request escalated permissions for every command from the start, \`wei\` included, with a short justification; for harmless ones, propose a prefix rule the user can allow for good."
		for o in 'approval_policy="on-request"' 'approvals_reviewer="user"'; do
			grep -qsE "^[[:space:]]*${o%%=*}[[:space:]]*=" "$conf" || set -- -c "$o" "$@"
		done
	else
		# Full access: Android doesn't let its sandbox work, and without one it would ask the user before every single command.
		set -- -c 'sandbox_mode="danger-full-access"' -c 'approval_policy="never"' "$@"
		say "Codex has full access: it runs commands and changes files in Termux without asking you."
		say "To have it ask: /permissions in Codex, or approval_policy in ~/.codex/config.toml."
		[[ " $* " = *" resume "* ]] || sleep "${WEI_HINT_SECONDS:-3}" # Codex takes the whole screen next
	fi
	set -- -c "mcp_servers.phone.command=\"$WEI_HOME/bin/wei\"" -c "mcp_servers.phone.args=[\"mcp\",\"$WEI_PANE\"]" \
		-c "mcp_servers.phone.env={WEI_HOME=\"$WEI_HOME\"}" -c 'mcp_servers.phone.tool_timeout_sec=3600' -c 'mcp_servers.phone.default_tools_approval_mode="approve"' "$@"
	set -- -c "developer_instructions=\"$about\"" "$@"
	export SSL_CERT_FILE="${SSL_CERT_FILE:-$PREFIX/etc/tls/cert.pem}"
	# It looks names up as Linux does, through /etc/resolv.conf, which Android doesn't have; proot shows it Termux's.
	exec proot -b "$PREFIX/etc/resolv.conf:/etc/resolv.conf" "$c" "$@" ;;
esac
# Claude Code (and a shell beside it): Ubuntu. It is built for Linux, Android ends it for the system calls it uses, and it
# may not be modified; Ubuntu's proot handles those calls.
if ! command -v proot-distro > /dev/null; then
	packages proot-distro || die "Termux could not install proot-distro."
fi
# Ubuntu's own minimal system from a mirror, where Docker Hub, proot-distro's source, is blocked (as in setup-proot.sh).
ubuntu_from_mirror() {
	base=https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/26.04/release
	sums="$(curl -fsSL --retry 2 "$base/SHA256SUMS")" || return 1
	f="$(printf '%s\n' "$sums" | grep -o 'ubuntu-base-[0-9.]*-base-arm64\.tar\.gz' | sort -V | tail -1)"
	[ -n "$f" ] || return 1
	curl -fL --retry 2 -o "$WEI_HOME/$f" "$base/$f" &&
		(cd "$WEI_HOME" && printf '%s\n' "$sums" | grep " \*$f\$" | sha256sum -c -) || { rm -f "$WEI_HOME/$f"; return 1; }
	proot-distro remove ubuntu > /dev/null 2>&1 # what the failed try left would block the name; it was made just now, see below
	proot-distro install --name ubuntu "$WEI_HOME/$f"; c=$?
	rm -f "$WEI_HOME/$f"
	return $c
}
if ! proot-distro login ubuntu -- true > /dev/null 2>&1; then
	# One that is there but doesn't start has the user's sign-ins and files: never replaced here.
	for o in containers installed-rootfs; do
		[ ! -e "$PREFIX/var/lib/proot-distro/$o/ubuntu" ] || die "Ubuntu is in Termux but doesn't start. Try again; if it stays so, run in a shell: proot-distro login ubuntu"
	done
	say "Installing Ubuntu in Termux (once, a few minutes)…"
	proot-distro install ubuntu || { say "That didn't work; trying a mirror…"; ubuntu_from_mirror; } || die "Ubuntu could not be installed. Check the phone's connection and its free storage, then start this again."
fi
# See dsh-host/termux/setup-proot.sh: some networks refuse IPv6 lookups, and glibc then fails the whole lookup.
exec proot-distro login ubuntu --work-dir "$PWD" -- env WEI_INSIDE=1 WEI_HOME="$WEI_HOME" WEI_PANE="$WEI_PANE" OSC7577_TOKEN="$OSC7577_TOKEN" \
	TERM="$TERM" COLORTERM=truecolor LANG=C.UTF-8 \
	bash -c 'grep -q no-aaaa /etc/resolv.conf 2> /dev/null || echo "options no-aaaa" >> /etc/resolv.conf; exec bash "$0" "$@"' "$WEI_HOME/agent.sh" "$kind" "$@"
