# Panchii

A native Android safety-alert starter app with three large alert buttons.

## What it does

- Lets the user save and remove multiple trusted phone numbers on the device; saved numbers are hidden from the contact list.
- Opens the system SMS app with the selected alert prefilled; the user reviews and sends it.
- Offers an optional automatic-alert mode. After the user enables it and grants Android's SMS, call, and phone-state permissions once, each alert sends an SMS to all saved contacts without opening a composer.
- In automatic mode, emergency alerts (including repeat-press escalation) call saved contacts in order. The next number is dialed after the current call ends; the user can stop the remaining calls in the app.
- Offers optional nearby emergency sharing to opted-in Panchii users within 1 km. Nearby sharing is off until explicitly enabled. Responders must explicitly enable “Available to help”; their location is shared only while Panchii stays open and expires shortly after leaving.
- For automatic emergency alerts, requests a current location fix and includes a Google Maps link in the SMS to every saved contact; if permission is denied or no recent fix is available, the alert and call sequence still proceed and the SMS says location could not be retrieved.
- Escalates a second alert-button press within two seconds to an emergency message.
- Does not continuously track location or prevent the user from disabling location or powering off the phone.

Automatic SMS and calls are off until explicitly enabled. Without automatic mode, alerts open a message draft and emergency alerts open the dialer for the first contact. Location can be unavailable or stale, and SMS delivery depends on the device, connectivity, and carrier. The app does not contact emergency services automatically.

## Set up the optional nearby responder service

Nearby responders are other Panchii users who have opted in; this is not a cell-tower broadcast. Firebase configuration and deployment are required before the nearby controls can work:

1. Create a Firebase project, add an Android app with application ID `com.example.safestep`, enable Anonymous sign-in, create Firestore, enable Cloud Messaging, and configure Firebase App Check.
2. Download that app's `google-services.json` into `app/`. This file is required for Firebase features, but is intentionally not included in this project.
3. In Firebase App Check, register a debug token for local development. The debug token is printed in Android logcat on first launch; keep it private. For release builds, register the Play Integrity provider and distribute through a supported Play Integrity track.
4. Install Node.js 22 and the Firebase CLI, sign in with an account authorized for the project, then from the project directory run `npm --prefix functions install` and `firebase deploy --only functions,firestore:rules`. The Functions and Firestore database are configured for `asia-south1` (Mumbai).
5. In Android Studio or with Gradle, build and install the app again after adding `google-services.json`. The Firebase Functions are protected by authenticated callable requests and App Check. The backend limits alerts to one every 30 seconds and five per hour per anonymous installation.

Nearby alerts share the sender's precise coordinates with opted-in responder devices inside 1 km so their notification can open the map. Responders do not receive the sender's phone number. Leaving Panchii removes responder availability; a short server expiry protects against stale presence if the device disconnects.

## Open and run

Open this folder in Android Studio, allow Gradle sync, and run the `app` configuration on an Android device or emulator (API 26 or newer). The project uses Android Gradle Plugin 8.7.3 and Kotlin 2.0.21.
