# Google Play Console Release Guide — Hebrewpreter

This repository builds a Play-Store-ready Android App Bundle (`.aab`) with package ID **`com.klapparmus.hebrewpreter`** (`targetSdk = 36`, `minSdk = 31`).

---

## 1. Create a Play Upload Keystore (One-Time)

Google Play rejects unsigned `.aab` bundles. Generate your private upload keystore once on your computer (never commit `.jks` files to Git):

```bash
keytool -genkeypair -v \
  -keystore hebrewpreter-upload.jks \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -alias hebrewpreter-upload
```

Then base64-encode it to add to GitHub Actions secrets:

```bash
# macOS / Linux
base64 -i hebrewpreter-upload.jks | tr -d '\n'
```

Add these 4 repository secrets in **GitHub → `klapparmus/ivritear` → Settings → Secrets and variables → Actions**:

| GitHub Secret | Local Env Var | Value |
| --- | --- | --- |
| `RELEASE_KEYSTORE_BASE64` | `HEBREWPRETER_RELEASE_STORE_FILE` (file path) | Base64 output from `hebrewpreter-upload.jks` |
| `RELEASE_STORE_PASSWORD` | `HEBREWPRETER_RELEASE_STORE_PASSWORD` | Keystore password you chose |
| `RELEASE_KEY_ALIAS` | `HEBREWPRETER_RELEASE_KEY_ALIAS` | `hebrewpreter-upload` |
| `RELEASE_KEY_PASSWORD` | `HEBREWPRETER_RELEASE_KEY_PASSWORD` | Key password you chose |

Re-run the **Android CI** workflow (Actions → Android CI → **Run workflow**) and download **`hebrewpreter-release-aab`** (`app-release.aab`, now signed!).

---

## 2. Create the App in Google Play Console

1. Open [Google Play Console](https://play.google.com/console) → **Create app**.
2. Fill in:
   - **App name:** `Hebrewpreter`
   - **Default language:** English (United States)
   - **App or game:** App
   - **Free or paid:** Free
3. Accept Developer Program Policies & US export laws → **Create app**.

---

## 3. Upload Signed `.aab` to Internal Testing (Fastest — No Public Review)

1. In the left sidebar, open **Test and release → Testing → Internal testing**.
2. Click **Create new release**.
3. Under **App signing**, click **Choose signing key → Use Google-generated key** (Google Play App Signing manages the final Play Store key while your upload keystore signs every future update).
4. Upload **`app-release.aab`** under **App bundles**.
5. Enter release name `2.0.1 (2)` and release notes → **Next → Save → Roll out to Internal testing**.

---

## 4. Install on Your Pixel 10 from Google Play Store

1. Switch to the **Testers** tab inside **Internal testing**.
2. Create an email list with the Google account signed into Play Store on your Pixel 10, check it, and click **Save**.
3. Copy the **Join on Android** opt-in link under **How testers join your test** and open it on your Pixel 10.
4. Tap **Accept invite → Download it on Google Play**.

---

## 5. Required Play Console Declarations (Before Closed/Production Track)

When moving beyond Internal Testing to Closed Testing or Production, Play Console will ask for two declarations:

- **Foreground Service Permission (`FOREGROUND_SERVICE_MICROPHONE`):**
  - *Use case:* Real-time always-on on-device Hebrew-to-Russian/English voice interpreter. Keeps capturing spoken Hebrew in the room and speaking translations into the user's Bluetooth earbud when the screen locks, with a persistent notification and one-tap **Turn Off** action.
  - *Demo video (if requested):* Record a 15-second screen capture showing tapping **Turn On Always-On Listening**, seeing the persistent notification, locking the screen briefly, and tapping **Turn Off**.
- **Data Safety Form:**
  - **Conversations, audio, transcripts & vocabulary:** Stored **100% locally on-device** (`filesDir/conversations/` and user-triggered `Downloads/Hebrewpreter/`); never collected, shared, or uploaded by Hebrewpreter (`allowBackup="false"`, zero direct `INTERNET` permission in app manifest).
  - **Diagnostics / App info (via Google ML Kit SDK):** Declare *App info and performance → Diagnostics* (optional/anonymized SDK usage metrics collected by Google ML Kit `com.google.mlkit:genai-prompt` per [Google ML Kit Data Disclosure](https://developers.google.com/ml-kit/android-data-disclosure)).

---

## 6. Shipping Future Updates

1. Increment `versionCode` (e.g., `2`) and `versionName` (e.g., `"2.0.1"`) in `app/build.gradle.kts`.
2. Push to `main` (GitHub Actions automatically builds and signs `hebrewpreter-release-aab`) or run locally:
   ```bash
   ./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:bundleRelease --no-daemon
   ```
