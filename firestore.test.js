const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {
  initializeTestEnvironment,
  assertSucceeds,
  assertFails,
} = require('@firebase/rules-unit-testing');
const {
  doc,
  getDoc,
  setDoc,
  updateDoc,
  collection,
  getDocs,
  query,
  orderBy,
  serverTimestamp,
  increment,
} = require('firebase/firestore');

const PROJECT_ID = 'com-aistudio-nomichat-kq-6deb9';
const DATABASE_ID = 'ai-studio-android-nomichat-c179c243-5000-4f9b-91a8-e4e3c0ffa23a';
const [HOST, PORT_STR] = (process.env.FIRESTORE_EMULATOR_HOST || '127.0.0.1:8085').split(':');

let testEnv;

test.before(async () => {
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      host: HOST,
      port: Number(PORT_STR),
      rules: fs.readFileSync(path.join(__dirname, 'firestore.rules'), 'utf8'),
    },
  });
});

test.after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

test.beforeEach(async () => {
  await testEnv.clearFirestore();
});

function buildViewPayload(ownerUid, viewerUid, overrides = {}) {
  return {
    ownerUid,
    viewerUid,
    viewerAppUserId: `app_${viewerUid}`,
    viewerName: 'Ali Khan',
    viewerUsername: 'ali_khan',
    viewerPhotoData: '',
    viewType: 'profile_picture',
    viewedProfilePicture: true,
    openedChat: false,
    seenByOwner: false,
    viewCount: 1,
    viewedAtMs: Date.now(),
    createdAt: serverTimestamp(),
    updatedAt: serverTimestamp(),
    ...overrides,
  };
}

test('unauthenticated users cannot read or write any collections', async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore(DATABASE_ID);
  await assertFails(getDoc(doc(unauthDb, 'public_handles', 'alice')));
  await assertFails(
    setDoc(doc(unauthDb, 'users', 'owner_1', 'profile_chat_views', 'viewer_1'), buildViewPayload('owner_1', 'viewer_1'))
  );
  await assertFails(getDocs(collection(unauthDb, 'users', 'owner_1', 'profile_chat_views')));
});

test('public handle supports single-doc owner write and signed-in peer get, but denies list scraping', async () => {
  const aliceDb = testEnv.authenticatedContext('uid_alice').firestore(DATABASE_ID);
  const bobDb = testEnv.authenticatedContext('uid_bob').firestore(DATABASE_ID);

  await assertSucceeds(
    setDoc(doc(aliceDb, 'public_handles', 'alice'), {
      authUid: 'uid_alice',
      userId: 'gusr_alice',
      handle: 'alice',
      displayName: 'Alice',
      photoData: '',
      createdAt: serverTimestamp(),
      updatedAt: serverTimestamp(),
    })
  );

  // Signed-in peer can read single handle doc
  await assertSucceeds(getDoc(doc(bobDb, 'public_handles', 'alice')));

  // Bulk list is strictly denied
  await assertFails(getDocs(collection(bobDb, 'public_handles')));

  // Bob cannot hijack Alice's handle
  await assertFails(
    setDoc(doc(bobDb, 'public_handles', 'alice'), {
      authUid: 'uid_bob',
      userId: 'gusr_bob',
      handle: 'alice',
      displayName: 'Mallory',
      photoData: '',
      createdAt: serverTimestamp(),
      updatedAt: serverTimestamp(),
    })
  );
});

test('viewer creates and increments profile/chat view event and owner lists & marks seen', async () => {
  const ownerDb = testEnv.authenticatedContext('uid_owner').firestore(DATABASE_ID);
  const viewerDb = testEnv.authenticatedContext('uid_viewer').firestore(DATABASE_ID);
  const intruderDb = testEnv.authenticatedContext('uid_intruder').firestore(DATABASE_ID);

  // Viewer creates view event (profile picture)
  await assertSucceeds(
    setDoc(
      doc(viewerDb, 'users', 'uid_owner', 'profile_chat_views', 'uid_viewer'),
      buildViewPayload('uid_owner', 'uid_viewer')
    )
  );

  // Owner queries list using the exact app orderBy query
  const listQuery = query(
    collection(ownerDb, 'users', 'uid_owner', 'profile_chat_views'),
    orderBy('viewedAtMs', 'desc')
  );
  const snap = await assertSucceeds(getDocs(listQuery));
  assert.equal(snap.size, 1);
  assert.equal(snap.docs[0].data().seenByOwner, false);
  assert.equal(snap.docs[0].data().viewCount, 1);

  // Owner marks view as seen
  await assertSucceeds(
    updateDoc(doc(ownerDb, 'users', 'uid_owner', 'profile_chat_views', 'uid_viewer'), {
      seenByOwner: true,
      updatedAt: serverTimestamp(),
    })
  );

  // Viewer subsequently opens chat -> increments viewCount, combines to 'both', resets seenByOwner = false
  await assertSucceeds(
    updateDoc(doc(viewerDb, 'users', 'uid_owner', 'profile_chat_views', 'uid_viewer'), {
      viewerAppUserId: 'app_uid_viewer',
      viewerName: 'Ali Khan',
      viewerUsername: 'ali_khan',
      viewerPhotoData: '',
      viewType: 'both',
      viewedProfilePicture: true,
      openedChat: true,
      seenByOwner: false,
      viewCount: increment(1),
      viewedAtMs: Date.now() + 100,
      updatedAt: serverTimestamp(),
    })
  );

  const afterOwnerSnap = await assertSucceeds(getDocs(listQuery));
  assert.equal(afterOwnerSnap.docs[0].data().viewCount, 2);
  assert.equal(afterOwnerSnap.docs[0].data().seenByOwner, false);
  assert.equal(afterOwnerSnap.docs[0].data().viewType, 'both');

  // Intruder cannot list owner's viewers or read viewer's record
  await assertFails(getDocs(listQuery));
  await assertFails(getDoc(doc(intruderDb, 'users', 'uid_owner', 'profile_chat_views', 'uid_viewer')));
});

test('security rules reject negative validation cases', async () => {
  const ownerDb = testEnv.authenticatedContext('uid_owner').firestore(DATABASE_ID);
  const viewerDb = testEnv.authenticatedContext('uid_viewer').firestore(DATABASE_ID);

  // 1. Viewer cannot set seenByOwner=true on create
  await assertFails(
    setDoc(
      doc(viewerDb, 'users', 'uid_owner', 'profile_chat_views', 'uid_viewer'),
      buildViewPayload('uid_owner', 'uid_viewer', { seenByOwner: true })
    )
  );

  // 2. Owner cannot create self-view or impersonate viewer
  await assertFails(
    setDoc(
      doc(ownerDb, 'users', 'uid_owner', 'profile_chat_views', 'uid_owner'),
      buildViewPayload('uid_owner', 'uid_owner')
    )
  );

  // 3. Reject extra 'id' field from @DocumentId leakage
  await assertFails(
    setDoc(
      doc(viewerDb, 'users', 'uid_owner', 'profile_chat_views', 'uid_viewer'),
      buildViewPayload('uid_owner', 'uid_viewer', { id: 'uid_viewer' })
    )
  );

  // 4. Reject oversized viewerPhotoData (>150000 chars)
  await assertFails(
    setDoc(
      doc(viewerDb, 'users', 'uid_owner', 'profile_chat_views', 'uid_viewer'),
      buildViewPayload('uid_owner', 'uid_viewer', { viewerPhotoData: 'a'.repeat(150001) })
    )
  );

  // 5. Reject future timestamp
  await assertFails(
    setDoc(
      doc(viewerDb, 'users', 'uid_owner', 'profile_chat_views', 'uid_viewer'),
      buildViewPayload('uid_owner', 'uid_viewer', { createdAt: new Date(Date.now() + 3600_000) })
    )
  );

  // Seed valid doc first
  await assertSucceeds(
    setDoc(
      doc(viewerDb, 'users', 'uid_owner', 'profile_chat_views', 'uid_viewer'),
      buildViewPayload('uid_owner', 'uid_viewer')
    )
  );

  // 6. Owner cannot forge viewerName or viewCount when updating seenByOwner
  await assertFails(
    updateDoc(doc(ownerDb, 'users', 'uid_owner', 'profile_chat_views', 'uid_viewer'), {
      seenByOwner: true,
      viewerName: 'Forged Name',
      updatedAt: serverTimestamp(),
    })
  );
});
