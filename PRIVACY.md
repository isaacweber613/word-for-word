# Privacy policy for Word for Word

Last updated: December 24, 2026. Developer: Isaac Weber.

Word for Word is an Android dictation app. You tap a floating button, speak, and the app types your exact words into the text box you're in.

## What happens to your recording

Tapping the floating button records audio until you tap again. With your own API key, the app sends the recording directly from your phone to OpenRouter. OpenRouter passes the audio to the speech-to-text model you picked. In the Play Store build, if you have not entered a key, the recording goes through Word for Word's server (a Cloudflare Worker), which passes it to OpenRouter. That server processes the recording in transit and does not store the recording or transcription in its database.

For free minutes, the app also sends a SHA-256 hash of its Android device ID. The server stores that hash, the UTC calendar month, and seconds used in a Cloudflare D1 database to enforce the monthly allowance. The hash can stay the same after reinstalling the app. These records currently have no automatic deletion schedule. So that a recording sent again after a lost connection is counted once, the server also keeps, with that hash, the recording's length, the time, and a one-way fingerprint made from its sound and a random name. The sound can't be rebuilt from it. Once it is more than about seven minutes old, the server deletes it the next time you open the app or send another recording, unless a recording is still waiting for you to try it again.

To stop free minutes from being used by anything other than the Play Store app, the Play Store build asks Google Play Integrity, once per install, to confirm that it is the app from Google Play on a phone that passes Google Play's basic checks. Google Play handles that check under its own terms and gives the app a token tied to the same device hash. The app sends the token to Word for Word's server, which asks Google to read it, keeps nothing from it, and gives the phone a code it sends with each later request. If the check fails, the server keeps the device hash, the phone's maker and model, its Android and app versions, why the check failed, how many times, and when, so the developer can help. That record is deleted if the phone passes later, unless the developer gave that phone hours.

If you subscribe or buy extra hours in the Play Store build, Google Play takes the payment. The app sends the purchase token Google Play gives it to Word for Word's server, with the same device hash. The server checks the purchase with Google and stores the token, the product, when the paid month ends, the hash of each phone it is used on, and the time used and left. Word for Word never receives your card details, name or Google account.

## Hours given to you

The developer can give a person hours each month without a subscription. Each person gets a link with an access code. Tapping the link on your phone opens Word for Word, which checks the code with Word for Word's server and keeps it on your phone.

The developer's list of people with hours holds the name he typed for each person, their code and their monthly hours. The app sends the code with each recording, and the server stores the time used per code per month.

When you share an audio or video file to Word for Word from another app, the app takes its sound on your phone and sends it the same way as a recording. The text is copied to your clipboard and saved in History.

## Live transcription with ElevenLabs

If you turn on Live transcription and enter your own ElevenLabs API key, the app sends what the microphone hears straight from your phone to [ElevenLabs](https://elevenlabs.io) while you record, instead of to OpenRouter. ElevenLabs handles it under its own terms and privacy policy.

Outside that and the Yiddish mode below, the app doesn't send your audio or text anywhere else.

OpenRouter and the model provider handle your audio under their own terms and privacy policies.

## Yiddish takes

When Yiddish is selected, holding the mic button or using the Yiddish shortcut sends that recording to a Yiddish speech model on the developer's PC through a Cloudflare Worker. If the PC is busy or off, the same Worker sends it to the developer's cloud copy of the same model (on Modal), which types it and keeps nothing; while you record in Yiddish, the app asks that Worker every 10 seconds to start the cloud copy in case it is needed, which sends no audio. The recording and the model text are kept on that PC for review and training to improve the Yiddish model. The app sends a random install ID and app version so takes from one installation can be grouped for training splits. The ID is not an account name, but voice and dictated words may themselves identify you. These takes currently have no automatic deletion schedule. The Play Store version shows this and asks you to agree before the first Yiddish recording; the versions from GitHub do not ask.

With Yiddish selected, sharing an audio or video file asks if it is Yiddish. If you answer Yiddish, the file is sent, kept and used the same way as a Yiddish take, marked as a shared file.

To stop sending recordings for training, use a quick tap or the normal shortcut, or pick another language. This does not delete takes already sent. If neither the PC nor the cloud copy is available, the recording uses the normal cloud model instead, through the free-minute server when applicable. A quick tap uses the normal cloud model without Yiddish training.

### Saving Yiddish texts to a website account

With Yiddish selected, you can sign in to yiddishvoicetotext.com, the developer's Yiddish transcription website, to keep your Yiddish texts in your history there. Android shows the Google accounts on your phone and you pick one. Google then gives the app a sign-in token with that account's name, email address and profile picture, and the app sends it to the website. The website finds or makes the account with that email address and gives the app a key that can only add texts to it; the app keeps that key in its private storage. After each Yiddish take, including shared files, the app sends the text (with speaker labels if you turned them on), its length and the time to that account, where it shows in your history and is kept until you delete it there. The recording itself is not sent to the website. Texts made while offline wait on the phone until it is back online. Nothing is charged for saving. Tap the same settings row to sign out, which stops this phone's key and drops texts not yet sent. The website's privacy policy, at yiddishvoicetotext.com/privacy, also applies.

To delete that account: tap the same settings row, then Delete account, or open yiddishvoicetotext.com/account in a browser and sign in with the same Google account. Tap Delete account at the bottom and confirm. This deletes the account, its texts, any kept recordings, its keys and its payment history at once; credit left on the account is lost. The website keeps only a note that the account's free minutes for the current month were used, so a new account with the same email doesn't get them twice that month. Deleting the website account does not delete Yiddish takes kept on the developer's PC; ask for those as described below.

## What stays on your phone

- **Your OpenRouter API key**, and your ElevenLabs API key if you enter one, stored in the app's private storage.
- **Your transcription history**, stored in the app's private storage. When a recording can't be typed, its audio is saved there with the entry; with Always save audio turned on, every recording's audio is saved. While you record, the sound is kept in a file in that storage and deleted once your words are typed; if the app is stopped in the middle, the recording goes to your history the next time the app starts. By default the app deletes entries and their audio after 24 hours. You can choose to keep them, and you can delete them at any time.

Uninstalling the app deletes both.

## Accessibility service

Word for Word uses Android's Accessibility service for two things:

- Showing the floating dictation button while your keyboard is open.
- Typing your dictated words into the text box you're in.

To do this, the app looks at the focused text box and the text already in it, so it can add your words at the cursor and skip grey placeholder text. It does not follow or send what you type or edit afterwards. If you enable a keyboard shortcut, the service filters key events to detect your selected shortcut. The app does not collect other screen content for analytics. You can disable the service in Android's Accessibility settings.

## Usage data

To see how the app is used and where it fails, the app sends anonymous usage counts to [PostHog](https://posthog.com), an analytics service. You can turn this off in Settings with "Share usage data".

What it sends:

- Events: the app opening or closing, a recording starting (by the on-screen button or the keyboard shortcut), a transcription working or failing (with the model name, the recording's length in seconds, and the error code), whether the text was typed, pasted, or only copied, and how long each upload took (compressing, connecting, sending, waiting for the answer) with its size.
- The app version and build, the Android version, and the phone's maker and model.
- A random ID made for this install, so counts can tell installs apart. It isn't linked to your name, account, or phone number.

PostHog also sees the internet address the data comes from, as any web service does.

PostHog never receives your recordings, your words, your transcription history, or your API key.

## Data collection

Word for Word has no accounts of its own, no ads, and no crash reporting. The optional sign-in above is an account on the developer's website. The developer's services process free-minute recordings in transit and retain Yiddish takes and usage records as described above. Your own OpenRouter API key is not sent to the developer's servers.

Network services, including Cloudflare, OpenRouter, model providers, and PostHog, receive network metadata such as your internet address. Their terms and privacy policies also apply. Analytics retention depends on the hosted PostHog project; this app does not enforce a remote deletion schedule.

## Retention and deletion requests

Deleting history or uninstalling removes local data, but does not delete Yiddish takes, server usage records, or analytics already sent. Turning off Share usage data stops future analytics collection by the app. That switch does not retract completed transfers, and deleting a take does not reverse model training already performed.

For a request about remote data, contact the developer through the issue link below and ask for a private contact method before sharing identifiers. For Yiddish takes, say when you made the recordings so they can be found. Do not post audio, dictated text, API keys, or identifiers in a public issue. Deletion requests are handled manually; the app has no automatic remote-deletion button. Providers may separately retain data under their own policies.

## Open source

Word for Word is open source. You can read the code at [github.com/isaacweber613/word-for-word](https://github.com/isaacweber613/word-for-word).

## Contact

For privacy questions, open an issue at [github.com/isaacweber613/word-for-word/issues](https://github.com/isaacweber613/word-for-word/issues).
