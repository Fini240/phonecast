# Agents on the phone

Claude Code, Codex or any other MCP client on the Mac can read and operate the paired phone through PhoneCast. No USB debugging: the phone side is PhoneCast's accessibility service ("Mouse & keyboard").

## Set up

PhoneCast on the phone needs "Mouse & keyboard" and notifications turned on. On the Mac, with PhoneCast running, register the server once, from the PhoneCast repo:

    claude mcp add --scope user phonecast -- python3 "$PWD/tools/phone-agent/phonecast_mcp.py"

(Codex: `codex mcp add phonecast -- python3 "$PWD/tools/phone-agent/phonecast_mcp.py"`.) It needs Python 3 and nothing else.

## How a session goes

1. The agent calls `phone_start` with a reason. The phone asks: Allow or Deny. No answer within 30 seconds is a no.
2. It reads the screen with `phone_screen` and acts with `phone_tap`, `phone_type`, `phone_scroll`, `phone_key` and `phone_open`. Every element has a ref that works only while the screen stays the same.
3. The session ends with `phone_stop`, the Stop button in the notification, a locked or dark screen, a lost connection, when the agent quits, or after 10 minutes.

Allow has to be tapped on the phone itself. A tap through the mirror or the shared mouse doesn't count.

## What the phone enforces

The rules are in `PhoneAgentPolicy.kt`, not in the Mac tools, because text on the screen can try to instruct the agent.

- **Never:** PhoneCast, system Settings, the notification shade, lock screen, app installers and stores, permission dialogs, Google Play services, payment, banking, wallet, authenticator and password apps, known payment and bank websites, screens asking for a PIN or password, and password or code fields.
- **Only after a yes on the phone for that one press:** anything that may send, post, call, delete, buy, share, sign in or confirm (English and German labels, descriptions and view ids), buttons without a readable label, most presses in an open chat, every press in the phone app, presses that need a real touch, and Enter outside a plain search.
- **Three refused or ignored questions** end the session.

Neither typed text nor screen contents are logged. The question on the phone shows what will be pressed, the app, the chat or page and the first 240 characters of the text waiting in the field.

## The Mac side

The app serves `~/.phonecast/phone-agent.sock` (folder 0700, socket 0600, same user only), never a network port. It passes on eight fixed operations and refuses everything else, with size and rate limits and one session at a time.

## Limits

- PhoneCast's browser page (port 27190) can send text messages without any of these checks, and an agent running as you can read its sign-in code from `~/.phonecast/agents/web-code`. The rules above cover only the phone tools.
- Any program running as you can open the socket. The name of the agent in the question is what the program says about itself.
- The rules recognise words. A button that sends something but is called something harmless is pressed without a question, and languages other than English and German are only partly covered.
- Codes that arrive in a message or mail are readable there; only the fields they are typed into are hidden. Web pages inside other apps have no address bar, so the website list doesn't apply to them.
- What the agent reads on the phone goes to the agent, and so to its AI provider.

## Tests

    cd android && ./gradlew :app:testDebugUnitTest          # rules, refs, session
    python3 tools/phone-agent/test_phonecast_mcp.py         # MCP server against a pretend socket

The first lines of `mac/Tests/phoneagent/main.swift` say how to run the second one against the app's real socket code.
