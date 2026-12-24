# Agents on the phone

Claude Code, Codex or any other MCP client on the Mac can read and operate the paired phone through Pockdoor. No USB debugging: the phone side is Pockdoor's accessibility service ("Mouse & keyboard").

## Set up

Pockdoor on the phone needs "Mouse & keyboard" and notifications turned on. On the Mac, turn on **Settings → AI agents on the phone** in Pockdoor (off by default; while it is off, the socket doesn't exist). Then register the server once, from the Pockdoor repo:

    claude mcp add --scope user phonecast -- python3 "$PWD/tools/phone-agent/phonecast_mcp.py"

(Codex: `codex mcp add phonecast -- python3 "$PWD/tools/phone-agent/phonecast_mcp.py"`.) It needs Python 3 and nothing else.

## How a session goes

1. The agent calls `phone_start` with a reason. The phone asks: Allow or Deny. No answer within 30 seconds is a no.
2. It reads the screen with `phone_screen` and acts with `phone_tap`, `phone_type`, `phone_scroll`, `phone_key` and `phone_open`. Every element has a ref that works only while the screen stays the same.
3. The session ends with `phone_stop`, the Stop button in the notification, a locked or dark screen, a lost connection, when the agent quits, or after 10 minutes.

Allow has to be tapped on the phone itself: while a question is open, the phone ignores the mirror's and the shared mouse's input, except letting go. If a touch from the computer may still be on its way, the phone doesn't ask, and the agent has to try again.

## What the phone enforces

The rules are in `PhoneAgentPolicy.kt`, not in the Mac tools, because text on the screen can try to instruct the agent.

- **Never:** Pockdoor, system Settings, the notification shade, lock screen, app installers and stores, permission dialogs, Google Play services, payment, banking, wallet, authenticator and password apps, known payment and bank websites, and every screen with a password or code field, a PIN pad or a request for a PIN, password or code. A screen that can't be read completely counts as one of these.
- **Only after a yes on the phone for that one press:** anything that may send, post, call, delete, buy, share, sign in or confirm (English and German labels, descriptions and view ids), buttons without a readable label, most presses in an open chat, every press in the phone app, and Enter, unless the keyboard shows its Search key (Android 13 and newer).
- **Refused:** elements that take no press of their own, and buttons that look the same as others when nothing beside them says which one is meant.
- **Three refused or ignored questions** end the session.

Neither typed text nor screen contents are logged. The question on the phone shows what will be pressed, the app, the list item it belongs to, the chat or page and the first 240 characters of the text waiting in the field.

## The Mac side

With the switch in Settings on, the app serves `~/.phonecast/phone-agent.sock` (folder 0700, socket 0600, same user only), never a network port. It passes on eight fixed operations and refuses everything else, with size and rate limits and one session at a time.

## Limits

**These rules limit an agent that uses this tool. They do not contain a program that runs as you on the Mac.** Such a program can use Pockdoor's pairing or the Agents web page (port 27190, sign-in code in `~/.phonecast/agents/web-code`) directly. That way it can control the phone, send text messages, answer notifications and open apps without a session, without a question and without these rules. Stop doesn't end that either. Only give agents that run without permission prompts access to a Mac account you would trust with the phone.

- The phone ignores input from Pockdoor while it asks. It can't tell whether another accessibility app or USB debugging presses Allow.
- With "Show the screen without asking" or "Use the camera without asking" on (phone settings, off by default), a program on the Mac can also start the mirror or the camera without a tap. An agent's phone session still asks every time.
- **Web pages:** Chrome ignores presses from apps, so Pockdoor puts the focus on the button and sends Android's OK key (Android 13 and newer). It doesn't press checkboxes, switches, sliders and lists on a page, because that key could send the whole form, nor elements that can't take the focus. The agent is told to ask you. After a press it is told "sent", not "worked".
- Some apps hide screens from tools like this one (Gmail's compose window), so an agent can't use those.
- A press that is already on its way to an app when you tap Stop still arrives.
- Any program running as you can open the socket. The name of the agent in the question is what the program says about itself.
- The rules recognise words. A button that sends something but is called something harmless is pressed without a question, and languages other than English and German are only partly covered.
- Codes that arrive in a message or mail can be readable there. The phone blocks the screens they are typed into, and texts with the usual wording ("enter the code", "verification code"). Web pages inside other apps have no address bar, so the website list doesn't apply to them.
- What the agent reads on the phone goes to the agent, and so to its AI provider.

## Tests

    cd android && ./gradlew :app:testDebugUnitTest          # rules, refs, session
    python3 tools/phone-agent/test_phonecast_mcp.py         # MCP server against a pretend socket

The first lines of `mac/Tests/phoneagent/main.swift` say how to run the second one against the app's real socket code.
