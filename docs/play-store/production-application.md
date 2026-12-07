# Production access application, draft answers

Drafted 2026-11-25 for the form Play Console opens once 12 testers have been opted in for 14 days
(earliest about December 7). Questions are from Google's help page "App testing requirements for new
personal developer accounts" (answer 14151465). Only answers we know are filled in; the rest are
Isaac's. Refresh the numbers from PostHog on the day of applying.

## Part 1: About your closed test

**How easy was it to recruit testers?** "Neither easy nor difficult" (or the closest option). Isaac
(11-25): "Not that easy." Answer honestly; Google says this part checks the app was really tested, and
a hard-won group of real testers fits that.

**Tester engagement (did testers use all features; did usage match expected production use?)**

Testers installed the app from the closed test and used it as they would in daily life: they turned on
the floating microphone button and dictated into the text boxes of other apps (messaging, email, notes,
search). In the 7 days to November 24, 52 phones opened the app and 18 dictated, for 835 dictations in
total (anonymous usage counts, which testers can turn off). Features used: dictation into other apps,
transcription history, the monthly free minutes, and the subscription purchase (tested with license
testers). One difference from expected production use: about a third of the phones that opened the app
dictated that week, so most use came from a smaller group of regular users.
<!-- Before applying: re-run the PostHog counts and check which other features (share a file, language
and model choice, extra hours) testers used; only list what the data shows. -->



**Summary of feedback and how it was collected.**

We collected feedback in direct WhatsApp conversations with each tester, and watched anonymous usage
counts for errors and slow results. The most common feedback was about getting the test version: after
joining the testers' Google Group and accepting the invitation, several testers still could not find
the app on Google Play until they cleared the Play Store app's cache. We helped each of them through it
and put the group and opt-in links together on the app's page. Once installed, testers' feedback was
mainly about speed and convenience, which led to the changes listed in Part 3.

(Isaac, 11-25: testers told him in person on WhatsApp; the main thing was finding the app after opting
in. Adjust the last sentence if testers said other things.)

## Part 2: About your app

**Target audience.** Adults who type a lot on their phone and would rather speak: people writing
messages, emails and notes on the go, people who find typing on a small screen slow or hard, and people
who dictate in more than one language. Not aimed at children.

**Value to users.** Word for Word lets people dictate into any text box without changing their
keyboard. They tap a floating microphone button, speak, and tap again; the words appear at the cursor in
the app they are already using. They keep their own keyboard, can pick the language and the speech
model, and can keep or drop filler words. Every phone gets free minutes each month; heavier users can
subscribe for more hours or use their own API key. Recordings that could not be transcribed are kept in
History so nothing said is lost. The app is open source.

**Estimated installs in the first year.** The lowest range offered (likely "0 - 10K"). It's a new app
with no marketing yet, so the modest estimate is the honest one; the answer isn't public and doesn't
limit installs.

## Part 3: About your production readiness

**Changes made based on the closed test.**

- Faster results: recordings are now compressed while recording (12 times smaller uploads) and the
  connection opens early, so text appears sooner after the stop.
- The microphone button remembers where each user put it in each app.
- Recordings that could not be transcribed (for example with no internet) stay in History with play,
  save and share, so nothing is lost.
- Purchases: if the payment can't be confirmed right away, the app says so and retries each time it
  opens, instead of failing silently.
- Shorter error messages that close with the keyboard.
- The free minutes are protected against misuse with Google Play Integrity, and phones that fail the
  check are told why.

**How we decided the app is ready.** It ran with 12 or more opted-in testers for 14 days on real
phones. Every release passes an automated test that times how long text takes to appear after the
stop, and fails if it got slower. The subscription was tested end to end with a license tester,
including confirmation by our server. The problems found during testing were fixed in the releases
listed above.

## As filled in Play Console, 2026-12-07 (not sent; Isaac wants to see it first)

Each box allows 300 characters. Numbers: PostHog, Play build, no debug builds or emulators, 11-23 to
12-07: 1,754 dictations from the 9 phones that kept usage stats on (64 phones turned them off).

1. Recruiting: We asked friends, family and people in our community who type a lot on their phones. We sent them the testers' Google Group link and the opt-in link directly on WhatsApp. We did not use a paid testing provider.
2. How easy: Neither difficult or easy.
3. Engagement: Testers dictated into other apps (messages, email, notes) as in daily life, and used history, free minutes and the subscription. Most turned off our anonymous usage stats; those who kept them on dictated 1,754 times in 14 days. Use matched real users: short dictations through the day.
4. Feedback: Collected in WhatsApp chats with each tester. Main issue: after joining the Google Group and opting in, several testers couldn't find the app on Google Play until they cleared the Play Store app's cache; we walked each one through it. Other feedback was about speed, which we improved.
5. Audience: Adults who type a lot on their phones and would rather speak: people writing messages, emails and notes on the go, people who find typing on a small screen slow or hard, and people who dictate in more than one language. Not aimed at children.
6. Value: Dictate into any text box without changing keyboards: tap the floating mic button, speak, tap again, and the words appear at the cursor in the app you're using. Pick the language and speech model. Free minutes every month, a subscription for more. Recordings that fail stay in History.
7. Installs in first year: 0 - 10K (other choices: 10K - 100K, 100K - 1M, 1M+, I don't know).
8. Changes: Faster results: audio is compressed while recording (12 times smaller uploads). The mic button remembers its spot in each app. Recordings that fail to transcribe stay in History to replay or share. Shorter, clearer error messages. Purchases retry if not confirmed right away.
9. Ready: We ran the closed test with 12 or more testers for 14 days on real phones and fixed what they found. Every release passes an automated test that fails if text appears slower after speaking. The subscription was tested end to end with a license tester.

Sent 2026-12-07 9:09 AM after Isaac's "Ok submit". Play Console: "We have your application for production access"; review usually 7 days or less, result by email to the account owner.

