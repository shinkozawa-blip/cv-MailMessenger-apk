const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_uid_001";
const BOB_UID = "bob_uid_002";
const EVE_UID = "eve_uid_003";
const ALICE_HASH = "a".repeat(64);
const BOB_HASH = "b".repeat(64);
const SAMPLE_PUB_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE" + "A".repeat(88);
const SAMPLE_FP = "4F8A 21C9 90BE 3D11 77A0 662F";
const CONV_ID = `${ALICE_UID}_${BOB_UID}`;

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Unauthenticated requests are denied across all collections", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).get());
  await assertFails(unauthDb.collection("directory").doc(ALICE_HASH).get());
  await assertFails(unauthDb.collection("conversations").get());
  await assertFails(
    unauthDb.collection("conversations").doc(CONV_ID).collection("messages").get()
  );
});

test("User profile is strictly isolated to owner and validates schema", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const now = new Date(Date.now() - 2000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).set({
      userId: ALICE_UID,
      email: "alice@gmail.com",
      emailHash: ALICE_HASH,
      displayName: "Alice",
      publicKeyB64: SAMPLE_PUB_KEY,
      safetyFingerprint: SAMPLE_FP,
      notificationsEnabled: true,
      autoSyncContacts: true,
      createdAt: now,
      updatedAt: now,
    })
  );

  // Cross-user read & listing denied
  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
  await assertFails(aliceDb.collection("users").get());

  // Partial update preserves immutable fields
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).update({
      notificationsEnabled: false,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Future timestamp rejected
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      notificationsEnabled: true,
      updatedAt: new Date(Date.now() + 60000),
    })
  );

  // Ghost field rejected
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      isAdmin: true,
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});

test("Directory supports exact hash lookup only and blocks enumeration", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const now = new Date(Date.now() - 2000);

  await assertSucceeds(
    aliceDb.collection("directory").doc(ALICE_HASH).set({
      userId: ALICE_UID,
      emailHash: ALICE_HASH,
      displayName: "Alice",
      publicKeyB64: SAMPLE_PUB_KEY,
      safetyFingerprint: SAMPLE_FP,
      updatedAt: now,
    })
  );

  // Exact hash get succeeds for signed-in peer
  await assertSucceeds(bobDb.collection("directory").doc(ALICE_HASH).get());
  // Listing/scraping denied
  await assertFails(bobDb.collection("directory").get());
  // Hijacking another user's entry denied
  await assertFails(
    bobDb.collection("directory").doc(ALICE_HASH).update({
      displayName: "Mallory",
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});

test("Contacts subcollection allows owner CRUD and blocks other users", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const now = new Date(Date.now() - 2000);

  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("contacts")
      .doc(BOB_UID)
      .set({
        contactUid: BOB_UID,
        displayName: "Bob",
        email: "bob@gmail.com",
        emailHash: BOB_HASH,
        publicKeyB64: SAMPLE_PUB_KEY,
        safetyFingerprint: SAMPLE_FP,
        source: "DEVICE_SYNC",
        verified: false,
        createdAt: now,
        updatedAt: now,
      })
  );

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("contacts").get()
  );
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("contacts").get()
  );
});

test("Conversations and encrypted messages enforce member isolation", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const eveDb = testEnv.authenticatedContext(EVE_UID).firestore();
  const now = new Date(Date.now() - 2000);

  await assertSucceeds(
    aliceDb.collection("conversations").doc(CONV_ID).set({
      memberUids: [ALICE_UID, BOB_UID],
      memberNames: { [ALICE_UID]: "Alice", [BOB_UID]: "Bob" },
      memberPublicKeys: { [ALICE_UID]: SAMPLE_PUB_KEY, [BOB_UID]: SAMPLE_PUB_KEY },
      memberFingerprints: { [ALICE_UID]: SAMPLE_FP, [BOB_UID]: SAMPLE_FP },
      selfVault: false,
      lastSenderUid: ALICE_UID,
      lastCiphertextB64: "YWJjZGVm",
      lastIvB64: "MTIzNDU2Nzg5MDEy",
      lastMessageType: "TEXT",
      lastVoiceDurationMs: 0,
      lastMessageAt: now,
      createdAt: now,
      updatedAt: now,
    })
  );

  // Filtered member query succeeds; unfiltered query fails
  await assertSucceeds(
    bobDb.collection("conversations").where("memberUids", "array-contains", BOB_UID).get()
  );
  await assertFails(bobDb.collection("conversations").get());
  await assertFails(eveDb.collection("conversations").doc(CONV_ID).get());

  // Valid encrypted voice message succeeds
  await assertSucceeds(
    aliceDb
      .collection("conversations")
      .doc(CONV_ID)
      .collection("messages")
      .doc("msg_001")
      .set({
        senderUid: ALICE_UID,
        memberUids: [ALICE_UID, BOB_UID],
        type: "VOICE",
        ciphertextB64: "ZW5jcnlwdGVkX2F1ZGlv",
        ivB64: "MTIzNDU2Nzg5MDEy",
        encryptionScheme: "ECDH-P256-AES256-GCM",
        voiceDurationMs: 4200,
        voiceMime: "audio/mp4",
        waveform: [12, 40, 80, 55, 20],
        createdAt: now,
      })
  );

  // Non-member cannot read messages
  await assertFails(
    eveDb
      .collection("conversations")
      .doc(CONV_ID)
      .collection("messages")
      .where("memberUids", "array-contains", EVE_UID)
      .get()
  );

  // Member query succeeds
  await assertSucceeds(
    bobDb
      .collection("conversations")
      .doc(CONV_ID)
      .collection("messages")
      .where("memberUids", "array-contains", BOB_UID)
      .get()
  );

  // Message update denied (immutable envelope)
  await assertFails(
    aliceDb
      .collection("conversations")
      .doc(CONV_ID)
      .collection("messages")
      .doc("msg_001")
      .update({ ciphertextB64: "dGFtcGVyZWQ=" })
  );
});
