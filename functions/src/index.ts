import { getApps, initializeApp } from "firebase-admin/app";
import { FieldValue, Timestamp, getFirestore } from "firebase-admin/firestore";
import { getMessaging } from "firebase-admin/messaging";
import { geohashForLocation, geohashQueryBounds } from "geofire-common";
import { HttpsError, onCall } from "firebase-functions/v2/https";

if (getApps().length === 0) {
  initializeApp();
}

const db = getFirestore();
const REGION = "asia-south1";
const SEARCH_RADIUS_METERS = 1_000;
const RESPONDER_TTL_MS = 90_000;
const ALERT_COOLDOWN_MS = 30_000;
const ALERTS_PER_HOUR = 5;

function isValidCoordinate(value: unknown): value is number {
  return typeof value === "number" && Number.isFinite(value);
}

function distanceMeters(
  first: { latitude: number; longitude: number },
  second: { latitude: number; longitude: number },
): number {
  const radians = (degrees: number) => degrees * Math.PI / 180;
  const latitudeDelta = radians(second.latitude - first.latitude);
  const longitudeDelta = radians(second.longitude - first.longitude);
  const haversine =
    Math.sin(latitudeDelta / 2) ** 2 +
    Math.cos(radians(first.latitude)) *
    Math.cos(radians(second.latitude)) *
    Math.sin(longitudeDelta / 2) ** 2;
  return 6_371_000 * 2 * Math.atan2(Math.sqrt(haversine), Math.sqrt(1 - haversine));
}

export const setResponderAvailability = onCall(
  { region: REGION, enforceAppCheck: true },
  async (request) => {
    const uid = request.auth?.uid;
    if (!uid) {
      throw new HttpsError("unauthenticated", "Sign-in is required.");
    }

    const active = request.data?.active;
    const responderRef = db.collection("responders").doc(uid);
    if (active === false) {
      await responderRef.delete();
      return { active: false };
    }
    if (active !== true) {
      throw new HttpsError("invalid-argument", "Availability must be true or false.");
    }

    const latitude = request.data?.latitude;
    const longitude = request.data?.longitude;
    if (
      !isValidCoordinate(latitude) || latitude < -90 || latitude > 90 ||
      !isValidCoordinate(longitude) || longitude < -180 || longitude > 180
    ) {
      throw new HttpsError("invalid-argument", "A valid current location is required.");
    }

    await responderRef.set({
      geohash: geohashForLocation([latitude, longitude]),
      latitude,
      longitude,
      updatedAt: FieldValue.serverTimestamp(),
      expiresAt: Timestamp.fromMillis(Date.now() + RESPONDER_TTL_MS),
    });
    return { active: true };
  },
);

export const registerResponderDevice = onCall(
  { region: REGION, enforceAppCheck: true },
  async (request) => {
    const uid = request.auth?.uid;
    if (!uid) {
      throw new HttpsError("unauthenticated", "Sign-in is required.");
    }
    const token = request.data?.token;
    if (
      typeof token !== "string" ||
      token.length < 20 ||
      token.length > 4_096
    ) {
      throw new HttpsError("invalid-argument", "A valid device token is required.");
    }
    await db.collection("users").doc(uid).set(
      { tokens: FieldValue.arrayUnion(token), updatedAt: FieldValue.serverTimestamp() },
      { merge: true },
    );
    return { registered: true };
  },
);

export const sendNearbyEmergencyAlert = onCall(
  { region: REGION, enforceAppCheck: true, timeoutSeconds: 30 },
  async (request) => {
    const uid = request.auth?.uid;
    if (!uid) {
      throw new HttpsError("unauthenticated", "Sign-in is required.");
    }

    const { latitude, longitude } = request.data ?? {};
    if (
      !isValidCoordinate(latitude) || latitude < -90 || latitude > 90 ||
      !isValidCoordinate(longitude) || longitude < -180 || longitude > 180
    ) {
      throw new HttpsError("invalid-argument", "A valid emergency location is required.");
    }

    const now = Date.now();
    const rateLimitRef = db.collection("alertRateLimits").doc(uid);
    const rateLimit = await db.runTransaction(async (transaction) => {
      const snapshot = await transaction.get(rateLimitRef);
      const previous = snapshot.data();
      const lastAlertAt = previous?.lastAlertAt?.toMillis?.() ?? 0;
      const windowStart = previous?.windowStart?.toMillis?.() ?? now;
      const count = previous?.count ?? 0;
      if (now - lastAlertAt < ALERT_COOLDOWN_MS) {
        return "cooldown" as const;
      }
      if (now - windowStart >= 60 * 60 * 1_000) {
        transaction.set(rateLimitRef, {
          lastAlertAt: Timestamp.fromMillis(now),
          windowStart: Timestamp.fromMillis(now),
          count: 1,
        });
        return "allowed" as const;
      }
      if (count >= ALERTS_PER_HOUR) {
        return "limit" as const;
      }
      transaction.set(rateLimitRef, {
        lastAlertAt: Timestamp.fromMillis(now),
        windowStart: Timestamp.fromMillis(windowStart),
        count: count + 1,
      });
      return "allowed" as const;
    });
    if (rateLimit === "cooldown") {
      throw new HttpsError("resource-exhausted", "Please wait before sending another nearby alert.");
    }
    if (rateLimit === "limit") {
      throw new HttpsError("resource-exhausted", "Nearby alert limit reached for this hour.");
    }

    const center = { latitude, longitude };
    const bounds = geohashQueryBounds([latitude, longitude], SEARCH_RADIUS_METERS);
    const responderSnapshots = await Promise.all(
      bounds.map(([start, end]) =>
        db.collection("responders")
          .orderBy("geohash")
          .startAt(start)
          .endAt(end)
          .get(),
      ),
    );
    const nearbyUids = new Set<string>();
    for (const snapshot of responderSnapshots) {
      for (const document of snapshot.docs) {
        const responder = document.data();
        if (
          document.id !== uid &&
          responder.expiresAt instanceof Timestamp &&
          responder.expiresAt.toMillis() > now &&
          isValidCoordinate(responder.latitude) &&
          isValidCoordinate(responder.longitude) &&
          distanceMeters(center, {
            latitude: responder.latitude,
            longitude: responder.longitude,
          }) <= SEARCH_RADIUS_METERS
        ) {
          nearbyUids.add(document.id);
        }
      }
    }

    if (nearbyUids.size === 0) {
      return { notified: 0 };
    }

    const userSnapshots = await Promise.all(
      [...nearbyUids].map((responderUid) =>
        db.collection("users").doc(responderUid).get(),
      ),
    );
    const tokens = userSnapshots.flatMap((snapshot) => {
      const registeredTokens = snapshot.data()?.tokens;
      return Array.isArray(registeredTokens)
        ? registeredTokens.filter(
          (token): token is string => typeof token === "string" && token.length > 0,
        )
        : [];
    });
    if (tokens.length === 0) {
      return { notified: 0 };
    }

    const mapUrl = `https://maps.google.com/?q=${latitude},${longitude}`;
    let notified = 0;
    for (let index = 0; index < tokens.length; index += 500) {
      const batch = tokens.slice(index, index + 500);
      const result = await getMessaging().sendEachForMulticast({
        tokens: batch,
        data: {
          type: "nearby_emergency",
          title: "Nearby SafeStep emergency",
          body: "An opted-in person nearby needs help. Tap to view their shared location.",
          latitude: String(latitude),
          longitude: String(longitude),
          mapUrl,
          expiresAt: String(now + 5 * 60 * 1_000),
        },
        android: {
          priority: "high",
          ttl: 5 * 60 * 1_000,
          notification: { channelId: "nearby_emergency_alerts" },
        },
      });
      notified += result.successCount;
      const staleTokens = result.responses.flatMap((response, responseIndex) =>
        response.error?.code === "messaging/registration-token-not-registered" ||
        response.error?.code === "messaging/invalid-registration-token"
          ? [batch[responseIndex]]
          : [],
      );
      if (staleTokens.length > 0) {
        await Promise.all(
          userSnapshots.map((snapshot) => {
            const userTokens = snapshot.data()?.tokens;
            const matching = staleTokens.filter(
              (token) => Array.isArray(userTokens) && userTokens.includes(token),
            );
            return matching.length > 0
              ? snapshot.ref.update({ tokens: FieldValue.arrayRemove(...matching) })
              : Promise.resolve();
          }),
        );
      }
    }
    return { notified };
  },
);
