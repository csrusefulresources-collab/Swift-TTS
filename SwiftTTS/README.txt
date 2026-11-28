Swift TTS - five-language TTS switcher for TalkBack / Jieshuo
Languages: English, Urdu, Arabic, Hindi, Chinese (each can use its own installed TTS engine)

BUILD (GitHub):
1. Upload everything inside this folder to a new GitHub repository (keep the .github folder).
2. Open the Actions tab, choose "Build APK", press "Run workflow".
3. When it finishes, download the artifact "SwiftTTS-APK" and install the APK.

USE:
1. Open Swift TTS, choose an engine (and voice) for each language, then press Test configured languages.
2. Phone Settings > Text-to-speech output > Preferred engine > Swift TTS.

Updating: new builds are signed with the same key (app/smartswitcher.jks), so they install over the old one,
and your saved settings stay. Every update has a higher versionCode in app/build.gradle (this one: 2026112901,
version 3.10). The version is shown at the top of the app. See CHANGELOG.txt for what changed.
