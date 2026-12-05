const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_123";
const BOB_UID = "bob_456";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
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

test("Unauthenticated user cannot read or write memories or messages", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const now = new Date(Date.now() - 1000);

  await assertFails(unauthDb.collection(`users/${ALICE_UID}/memories`).get());
  await assertFails(
    unauthDb.collection(`users/${ALICE_UID}/memories`).doc("mem_1").set({
      userId: ALICE_UID,
      content: "Unauthorized memory",
      category: "FACT",
      createdAt: now,
      updatedAt: now,
    })
  );
  await assertFails(unauthDb.collection(`users/${ALICE_UID}/messages`).get());
  await assertFails(
    unauthDb.collection(`users/${ALICE_UID}/messages`).doc("msg_1").set({
      userId: ALICE_UID,
      role: "USER",
      text: "Hello",
      createdAt: now,
    })
  );
});

test("Authenticated owner can create, list, update, and delete valid MemoryNote", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const created = new Date(Date.now() - 10000);
  const updated = new Date(Date.now() - 1000);

  await assertSucceeds(
    aliceDb.collection(`users/${ALICE_UID}/memories`).doc("mem_1").set({
      userId: ALICE_UID,
      content: "Mere bhai ka naam Rohit hai",
      category: "CONTACT",
      createdAt: created,
      updatedAt: created,
    })
  );

  await assertSucceeds(
    aliceDb.collection(`users/${ALICE_UID}/memories`).orderBy("createdAt").get()
  );

  await assertSucceeds(
    aliceDb.collection(`users/${ALICE_UID}/memories`).doc("mem_1").update({
      content: "Mere bhai ka Instagram @rohit_k hai",
      category: "CONTACT",
      updatedAt: updated,
    })
  );

  // Reject immutable createdAt mutation
  await assertFails(
    aliceDb.collection(`users/${ALICE_UID}/memories`).doc("mem_1").update({
      createdAt: updated,
      updatedAt: updated,
    })
  );

  // Reject @DocumentId id key or ghost field on create
  await assertFails(
    aliceDb.collection(`users/${ALICE_UID}/memories`).doc("mem_2").set({
      id: "mem_2",
      userId: ALICE_UID,
      content: "Invalid id field",
      category: "FACT",
      createdAt: created,
      updatedAt: created,
    })
  );

  // Reject invalid category
  await assertFails(
    aliceDb.collection(`users/${ALICE_UID}/memories`).doc("mem_3").set({
      userId: ALICE_UID,
      content: "Invalid category",
      category: "ADMIN_OVERRIDE",
      createdAt: created,
      updatedAt: created,
    })
  );

  // Reject future timestamp
  await assertFails(
    aliceDb.collection(`users/${ALICE_UID}/memories`).doc("mem_4").set({
      userId: ALICE_UID,
      content: "Future timestamp",
      category: "FACT",
      createdAt: new Date(Date.now() + 60000),
      updatedAt: new Date(Date.now() + 60000),
    })
  );

  await assertSucceeds(
    aliceDb.collection(`users/${ALICE_UID}/memories`).doc("mem_1").delete()
  );
});

test("Authenticated owner can create, list, and delete SavedMessage with optional tool fields", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const created = new Date(Date.now() - 5000);

  await assertSucceeds(
    aliceDb.collection(`users/${ALICE_UID}/messages`).doc("msg_1").set({
      userId: ALICE_UID,
      role: "USER",
      text: "WhatsApp kholo",
      createdAt: created,
    })
  );

  await assertSucceeds(
    aliceDb.collection(`users/${ALICE_UID}/messages`).doc("msg_2").set({
      userId: ALICE_UID,
      role: "TOOL",
      text: "WhatsApp khol diya",
      toolName: "App Launcher",
      toolSuccess: true,
      createdAt: created,
    })
  );

  await assertSucceeds(
    aliceDb.collection(`users/${ALICE_UID}/messages`).orderBy("createdAt").get()
  );

  // Updates to messages are disallowed
  await assertFails(
    aliceDb.collection(`users/${ALICE_UID}/messages`).doc("msg_1").update({
      text: "Tampered message",
    })
  );

  await assertSucceeds(
    aliceDb.collection(`users/${ALICE_UID}/messages`).doc("msg_1").delete()
  );
});

test("Cross-user access to another user's memories or messages is denied", async () => {
  const created = new Date(Date.now() - 10000);
  await testEnv.withSecurityRulesDisabled(async (context) => {
    await context.firestore().collection(`users/${BOB_UID}/memories`).doc("bob_mem").set({
      userId: BOB_UID,
      content: "Bob's private memory",
      category: "FACT",
      createdAt: created,
      updatedAt: created,
    });
  });

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(aliceDb.collection(`users/${BOB_UID}/memories`).doc("bob_mem").get());
  await assertFails(aliceDb.collection(`users/${BOB_UID}/memories`).get());
  await assertFails(
    aliceDb.collection(`users/${BOB_UID}/memories`).doc("bob_mem").update({
      content: "Hijacked",
      updatedAt: new Date(Date.now() - 1000),
    })
  );
  await assertFails(aliceDb.collection(`users/${BOB_UID}/memories`).doc("bob_mem").delete());
});
