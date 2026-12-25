# Changelog

User-visible changes, in the spirit of [Keep a Changelog](https://keepachangelog.com).

## [Unreleased]

## [0.5.2] - 2026-12-25

### Changed

- A job's feed opens at the start of its first unread post.
- Tapping a scheduled job's notification opens the job's feed, rather than
  that one run on its own.

## [0.5.1] - 2026-12-21

### Changed

- Tapping a notification opens the chat at the start of the reply or question
  it is about, rather than at the end of the chat.

## [0.5.0] - 2026-12-17

### Added

- Text you type but don't send stays with its chat, and with a job's reply
  box, as a draft. A pencil marks chats and jobs with a draft in the list and
  in the drawer.

### Changed

- The app opens where you left it if you were away less than 30 minutes,
  whatever was last said in the chat; otherwise it starts a new chat.

### Fixed

- Text typed in one chat no longer shows up in the next chat you open.

## [0.4.0] - 2026-12-05

### Changed

- The app works with the Hermes gateway's Webapp listener instead of
  `hermes dashboard`, and needs Hermes Agent v0.23.6. Run
  `hermes gateway migrate --backends --apply` to set it up, and restart only
  the gateway after installing the plugin.
- Replying in a cron run's chat needs the job to deliver to the inbox
  (`deliver: inbox`, or combined, like `origin,inbox`). A run you reply to
  becomes an ordinary chat in the session list and leaves the job's feed. If
  you reply within a few seconds of the run ending, Hermes can refuse until
  the gateway ends the session.
- Empty new chats no longer appear in the session list or in search.
- `/title` and other commands run in Hermes.
- `/model --global` also sets Hermes' default model, and asks for
  confirmation for expensive models.
- After a dropped connection the chat resumes the session.
- Approval and question pushes follow the session's surface, so they also
  arrive for inbox runs you continued.
- The app no longer answers sudo and secret prompts it can't show; other
  clients can.

## [0.3.1] - 2026-11-11

### Changed

- The drawer's "Scheduled" section starts collapsed; tap it to see the jobs.
  While it is closed, a dot shows that a job has a report you haven't read.
- Like the full list, the drawer leaves out cron jobs that have nothing to
  show, such as jobs that haven't reported anything for a while.
- The search field has a solid background like the message field, so the
  list no longer shows through it.

### Added

- An ✕ in the message field clears what you typed.

### Fixed

- Sending a message scrolls the chat to its end, so your message is in view
  even when you had scrolled up.
- When Hermes refuses a message because the chat is open in a terminal or
  another Hermes window, the app says so in Hermes' own words instead of
  showing its internal details.

## [0.3.0] - 2026-11-11

### Added

- Typing "/" in a chat opens a menu with Hermes' commands and skills. Pick one
  to insert it, or keep typing to narrow the list.
- A model chip next to the message field opens the session options: pick one
  of your favorite models, set the reasoning level, and turn fast mode and
  YOLO on or off. These options only change the current chat; Hermes' default
  stays as it is.
- Typing /model, /reasoning, /fast or /yolo with arguments works as it does in
  Hermes. /reasoning, /fast and /yolo apply to the current chat only, unless
  you add --global; the exception is /reasoning show, hide, full and clamp,
  which set how Hermes displays reasoning and always go into its config.
  /model follows Hermes' own rules: --global changes Hermes' default,
  --session keeps the change to this chat. Without arguments they open the
  session options, which always change only the current chat.
- Settings has a new "Favorite models" screen (stored on this phone): search
  Hermes' models, star the ones you want, and drag them into the order the
  options sheet shows.
- Notifications for Hermes' scheduled job reports, for approvals and questions
  that wait for you, and for finished replies in chats you have sent a message
  in from the app. An approval's notification goes away once it is answered
  elsewhere. They arrive through UnifiedPush, so you need the ntfy app on the
  phone and the hermes-app plugin on your Hermes server (see
  server/README.md). Pushes are end-to-end encrypted: ntfy only ever sees
  ciphertext.
- Each scheduled job has a notification rule, set from the job's feed: off,
  every report, or only when the report matches a regular expression.
- "Needs answer" now also shows up from notifications, so a question that
  arrives while the app is closed is marked as waiting for you.
- Settings shows whether notifications are registered and can send a test
  notification.

## [0.2.2] - 2026-11-10

### Fixed

- Rotating the phone keeps a chat where you had scrolled to instead of jumping
  to its end.
- After a reconnect, an approval that arrives at the same moment is no longer
  marked as answered elsewhere, and one that timed out while away shows that.
- An approval you answer right after the app reconnects keeps your answer
  instead of reopening.

## [0.2.1] - 2026-11-09

### Fixed

- The app no longer crashes at start when the list shows cron jobs.

## [0.2.0] - 2026-11-07

### Added

- Cron jobs get one entry each instead of one per run: in a new "Scheduled"
  section at the top of the drawer, and in the full list on the day the job
  last reported something. The unread dot shows when there is a new report.
- Opening a job shows what each of its runs reported, oldest at the top and
  newest at the bottom. "Show the whole run" opens a run's chat; a message
  written below the feed continues the newest run's chat.

### Changed

- The scroll-to-end button scrolls quickly to the end instead of jumping there.
- Runs that had nothing to report (`[SILENT]`) are no longer shown.
- A cron run's chat folds everything before its final reply into one
  "Show work" line, which opens on a tap.
- Once a day, cron runs older than a week that were read, or that had nothing
  to report, are archived in Hermes (not deleted), so they also leave the
  Desktop's and the CLI's session lists.

## [0.1.1] - 2026-11-06

### Fixed

- With the keyboard open, the composer sits right on top of it and the top
  bar stays in place, instead of floating halfway up the screen.
- Closing the keyboard folds an empty composer back into its one-row pill.

## [0.1.0] - 2026-11-06

### Added

- Sign in to a Hermes dashboard (password login) at an address of your choice:
  plain HTTP over Tailscale or HTTPS behind a proxy.
- Opens into a new chat, or into the chat you used in the last 30 minutes.
- Chats stream their replies, render Markdown, collapse tool calls into one
  line, and show approval and clarify cards that you answer in place. An
  approval counts down to the server's own timeout.
- The connection comes back by itself after the phone sleeps or loses the
  network, and the reply continues where it was.
- A drawer with pinned chats, the ten most recent ones and "View all".
- The full list of chats and cron runs by day, with unread dots, rename, pin
  and archive on long-press.
- Search across all messages, showing the text around the match.
- A cron run's chat shows its job prompt collapsed to one line.
- Dark mode follows the system.
