const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {
  initializeTestEnvironment,
  assertSucceeds,
  assertFails,
} = require('@firebase/rules-unit-testing');

const PROJECT_ID = 'com-aistudio-nomichat-kq-6deb9';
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
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

function pastDate(msOffset = 1000) {
  return new Date(Date.now() - msOffset);
}

function buildPublicHandlePayload(authUid, handle, overrides = {}) {
  return {
    authUid,
    userId: authUid,
    handle,
    displayName: handle,
    photoData: '',
    bannerData: '',
    bio: 'Dream Big...',
    online: true,
    showOnlineStatus: true,
    verified: false,
    accountStatus: 'active',
    createdAt: pastDate(),
    updatedAt: pastDate(),
    ...overrides,
  };
}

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
    createdAt: pastDate(),
    updatedAt: pastDate(),
    ...overrides,
  };
}

function buildChatSummaryPayload(chatId, senderUid, peerUid, messageId, overrides = {}) {
  return {
    chatId,
    participantUids: [senderUid, peerUid].sort(),
    lastMessageText: 'Hello Neon!',
    lastSenderUid: senderUid,
    lastSenderHandle: senderUid,
    lastSenderName: 'Sender',
    lastMessageId: messageId,
    lastMessageTimeLabel: '12:00 PM',
    lastActivityMs: Date.now(),
    updatedAt: pastDate(),
    ...overrides,
  };
}

function buildMessagePayload(senderUid, peerUid, overrides = {}) {
  return {
    senderUid,
    recipientUid: peerUid,
    participantUids: [senderUid, peerUid].sort(),
    senderUsername: senderUid,
    senderDisplayName: 'Sender',
    senderPhotoData: '',
    senderContactId: 'c_1',
    recipientUsername: peerUid,
    recipientDisplayName: 'Peer User',
    text: 'Hello Neon!',
    messageType: 'text',
    mediaData: '',
    durationSec: 0,
    timeLabel: '12:00 PM',
    receiptStatus: 'sent',
    isOneSeen: false,
    isOpened: false,
    aiGenerated: false,
    replyToText: '',
    replyToSender: '',
    replyToMessageId: '',
    createdAtMs: Date.now(),
    createdAt: pastDate(),
    updatedAt: pastDate(),
    ...overrides,
  };
}

function buildStoryPayload(authorUid, overrides = {}) {
  const now = Date.now();
  return {
    authorUid,
    userId: authorUid,
    authorName: 'Alice',
    authorUsername: 'alice',
    authorPhotoData: '',
    mediaData: 'data:image/jpeg;base64,AAAA',
    mediaType: 'image',
    caption: 'Hello world',
    storyFont: 'noto_nastaliq',
    musicTag: '',
    overlayText: '',
    overlayColorHex: 0xFFFFFFFF,
    overlayYFraction: 0.5,
    overlayXFraction: 0.5,
    stickersJson: '',
    drawingJson: '',
    cropMode: 'crop',
    rotationDegrees: 0,
    viewedByUids: [],
    likedByUids: [],
    createdAtMs: now,
    expiresAtMs: now + 86_400_000,
    createdAt: pastDate(),
    updatedAt: pastDate(),
    ...overrides,
  };
}

test('unauthenticated users cannot read or write any collections', async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection('public_handles').doc('alice').get());
  await assertFails(unauthDb.collection('users').doc('uid_alice').get());
  await assertFails(
    unauthDb.collection('users').doc('owner_1').collection('profile_chat_views').doc('viewer_1')
      .set(buildViewPayload('owner_1', 'viewer_1'))
  );
  await assertFails(unauthDb.collection('users').doc('owner_1').collection('profile_chat_views').get());
  await assertFails(unauthDb.collection('chats').get());
  await assertFails(unauthDb.collection('stories').get());
});

test('public handle supports single-doc owner write, merge update without createdAt overwrite, and denies scraping', async () => {
  const aliceDb = testEnv.authenticatedContext('uid_alice').firestore();
  const bobDb = testEnv.authenticatedContext('uid_bob').firestore();

  await assertSucceeds(
    aliceDb.collection('public_handles').doc('alice')
      .set(buildPublicHandlePayload('uid_alice', 'alice', { displayName: 'Alice' }))
  );

  // Merge update omitting createdAt succeeds while preserving createdAt
  await assertSucceeds(
    aliceDb.collection('public_handles').doc('alice').set(
      {
        authUid: 'uid_alice',
        userId: 'uid_alice',
        handle: 'alice',
        displayName: 'Alice Updated',
        photoData: '',
        bannerData: '',
        bio: 'Updated bio',
        online: true,
        showOnlineStatus: true,
        verified: false,
        accountStatus: 'active',
        updatedAt: pastDate(500),
      },
      { merge: true }
    )
  );

  await assertSucceeds(bobDb.collection('public_handles').doc('alice').get());
  await assertFails(bobDb.collection('public_handles').get());

  await assertFails(
    bobDb.collection('public_handles').doc('alice')
      .set(buildPublicHandlePayload('uid_bob', 'alice', { displayName: 'Mallory' }))
  );
});

test('owner can manage private profile and contacts, peers are denied', async () => {
  const aliceDb = testEnv.authenticatedContext('uid_alice').firestore();
  const bobDb = testEnv.authenticatedContext('uid_bob').firestore();

  await assertSucceeds(
    aliceDb.collection('users').doc('uid_alice').set({
      userId: 'uid_alice',
      displayName: 'Alice',
      username: 'alice',
      email: 'alice@example.com',
      bio: 'Hello',
      dob: '2000-01-01',
      provider: 'google',
      photoData: '',
      bannerData: '',
      profileVisibility: 'everyone',
      allowedViewerUids: [],
      maxProfileViewers: 0,
      online: true,
      showOnlineStatus: true,
      verified: false,
      accountStatus: 'active',
      updatedAt: pastDate(),
    }, { merge: true })
  );

  await assertSucceeds(
    aliceDb.collection('users').doc('uid_alice').collection('contacts').doc('c_bob').set({
      contactId: 'c_bob',
      userId: 'uid_alice',
      peerUid: 'uid_bob',
      username: 'bob',
      name: 'Bob',
      updatedAtMs: Date.now(),
      updatedAt: pastDate(),
    }, { merge: true })
  );

  await assertSucceeds(aliceDb.collection('users').doc('uid_alice').get());
  await assertSucceeds(aliceDb.collection('users').doc('uid_alice').collection('contacts').get());

  await assertFails(bobDb.collection('users').doc('uid_alice').get());
  await assertFails(bobDb.collection('users').doc('uid_alice').collection('contacts').get());
  await assertFails(
    bobDb.collection('users').doc('uid_alice').collection('contacts').doc('c_hack').set({
      contactId: 'c_hack',
      userId: 'uid_alice',
      name: 'Hack',
      updatedAtMs: Date.now(),
      updatedAt: pastDate(),
    })
  );
});

test('two-participant messaging enforces membership, receipt transitions, permanent delete, and denies third parties', async () => {
  const aliceDb = testEnv.authenticatedContext('uid_alice').firestore();
  const bobDb = testEnv.authenticatedContext('uid_bob').firestore();
  const malloryDb = testEnv.authenticatedContext('uid_mallory').firestore();

  const chatId = 'dm_uid_alice__uid_bob';
  const msgId = 'm_001';

  await assertSucceeds(
    aliceDb.collection('chats').doc(chatId)
      .set(buildChatSummaryPayload(chatId, 'uid_alice', 'uid_bob', msgId), { merge: true })
  );

  await assertSucceeds(
    aliceDb.collection('chats').doc(chatId).collection('messages').doc(msgId)
      .set(buildMessagePayload('uid_alice', 'uid_bob', { isOneSeen: true }))
  );

  // Third party cannot read msg, run unfiltered list, or list another participant's messages
  await assertFails(malloryDb.collection('chats').doc(chatId).collection('messages').doc(msgId).get());
  await assertFails(malloryDb.collection('chats').doc(chatId).collection('messages').get());
  await assertFails(
    malloryDb.collection('chats').doc(chatId).collection('messages')
      .where('participantUids', 'array-contains', 'uid_alice').limit(100).get()
  );
  // Querying with Mallory's own UID leaks zero messages from Alice & Bob
  const malloryMsgs = await assertSucceeds(
    malloryDb.collection('chats').doc(chatId).collection('messages')
      .where('participantUids', 'array-contains', 'uid_mallory').limit(100).get()
  );
  assert.equal(malloryMsgs.size, 0);

  // Bob lists his messages using exact app query and gets the message
  const bobMsgs = await assertSucceeds(
    bobDb.collection('chats').doc(chatId).collection('messages')
      .where('participantUids', 'array-contains', 'uid_bob').limit(500).get()
  );
  assert.equal(bobMsgs.size, 1);
  assert.equal(bobMsgs.docs[0].data().text, 'Hello Neon!');

  // Bob marks delivered/read and opened
  await assertSucceeds(
    bobDb.collection('chats').doc(chatId).collection('messages').doc(msgId).update({
      receiptStatus: 'read',
      isOpened: true,
      updatedAt: pastDate(200),
    })
  );

  // Neither participant can tamper message text on update
  await assertFails(
    bobDb.collection('chats').doc(chatId).collection('messages').doc(msgId).update({
      text: 'Tampered',
      updatedAt: pastDate(100),
    })
  );

  // Mallory cannot delete message
  await assertFails(malloryDb.collection('chats').doc(chatId).collection('messages').doc(msgId).delete());

  // Participant Alice can permanently delete message
  await assertSucceeds(aliceDb.collection('chats').doc(chatId).collection('messages').doc(msgId).delete());
  const afterDelete = await assertSucceeds(
    bobDb.collection('chats').doc(chatId).collection('messages')
      .where('participantUids', 'array-contains', 'uid_bob').limit(500).get()
  );
  assert.equal(afterDelete.size, 0);
});

test('stories allow author create/delete, text and large video stories, 2D overlays, and signed-in viewer engagement updates', async () => {
  const aliceDb = testEnv.authenticatedContext('uid_alice').firestore();
  const bobDb = testEnv.authenticatedContext('uid_bob').firestore();

  await assertSucceeds(aliceDb.collection('stories').doc('st_1').set(buildStoryPayload('uid_alice')));
  await assertSucceeds(
    aliceDb.collection('stories').doc('st_text').set(
      buildStoryPayload('uid_alice', {
        mediaType: 'text',
        mediaData: '',
        overlayText: 'Floating Top Left',
        overlayXFraction: 0.2,
        overlayYFraction: 0.18,
      })
    )
  );
  await assertSucceeds(
    aliceDb.collection('stories').doc('st_video').set(
      buildStoryPayload('uid_alice', {
        mediaType: 'video',
        mediaData: 'a'.repeat(900000),
      })
    )
  );

  await assertSucceeds(
    bobDb.collection('stories').doc('st_1').update({
      viewedByUids: ['uid_bob'],
      likedByUids: ['uid_bob'],
      updatedAt: pastDate(200),
    })
  );

  // Viewer cannot edit caption
  await assertFails(
    bobDb.collection('stories').doc('st_1').update({
      caption: 'Hacked',
      updatedAt: pastDate(100),
    })
  );

  // Viewer cannot delete Alice's story
  await assertFails(bobDb.collection('stories').doc('st_1').delete());

  // Author can delete own story
  await assertSucceeds(aliceDb.collection('stories').doc('st_1').delete());
});

test('viewer creates and increments profile/chat view event and owner lists & marks seen', async () => {
  const ownerDb = testEnv.authenticatedContext('uid_owner').firestore();
  const viewerDb = testEnv.authenticatedContext('uid_viewer').firestore();
  const intruderDb = testEnv.authenticatedContext('uid_intruder').firestore();

  await assertSucceeds(
    viewerDb.collection('users').doc('uid_owner').collection('profile_chat_views').doc('uid_viewer')
      .set(buildViewPayload('uid_owner', 'uid_viewer', { createdAt: pastDate(2000), updatedAt: pastDate(2000) }))
  );

  const listQuery = ownerDb.collection('users').doc('uid_owner')
    .collection('profile_chat_views').orderBy('viewedAtMs', 'desc');
  const snap = await assertSucceeds(listQuery.get());
  assert.equal(snap.size, 1);
  assert.equal(snap.docs[0].data().seenByOwner, false);
  assert.equal(snap.docs[0].data().viewCount, 1);

  await assertSucceeds(
    ownerDb.collection('users').doc('uid_owner').collection('profile_chat_views').doc('uid_viewer').update({
      seenByOwner: true,
      updatedAt: pastDate(1000),
    })
  );

  await assertSucceeds(
    viewerDb.collection('users').doc('uid_owner').collection('profile_chat_views').doc('uid_viewer').update({
      viewerAppUserId: 'app_uid_viewer',
      viewerName: 'Ali Khan',
      viewerUsername: 'ali_khan',
      viewerPhotoData: '',
      viewType: 'both',
      viewedProfilePicture: true,
      openedChat: true,
      seenByOwner: false,
      viewCount: 2,
      viewedAtMs: Date.now() + 100,
      updatedAt: pastDate(500),
    })
  );

  const afterOwnerSnap = await assertSucceeds(listQuery.get());
  assert.equal(afterOwnerSnap.docs[0].data().viewCount, 2);
  assert.equal(afterOwnerSnap.docs[0].data().seenByOwner, false);
  assert.equal(afterOwnerSnap.docs[0].data().viewType, 'both');

  await assertFails(
    intruderDb.collection('users').doc('uid_owner').collection('profile_chat_views')
      .orderBy('viewedAtMs', 'desc').get()
  );
  await assertFails(
    intruderDb.collection('users').doc('uid_owner').collection('profile_chat_views').doc('uid_viewer').get()
  );
});

test('security rules reject negative validation cases', async () => {
  const ownerDb = testEnv.authenticatedContext('uid_owner').firestore();
  const viewerDb = testEnv.authenticatedContext('uid_viewer').firestore();

  await assertFails(
    viewerDb.collection('users').doc('uid_owner').collection('profile_chat_views').doc('uid_viewer')
      .set(buildViewPayload('uid_owner', 'uid_viewer', { seenByOwner: true }))
  );

  await assertFails(
    ownerDb.collection('users').doc('uid_owner').collection('profile_chat_views').doc('uid_owner')
      .set(buildViewPayload('uid_owner', 'uid_owner'))
  );

  await assertFails(
    viewerDb.collection('users').doc('uid_owner').collection('profile_chat_views').doc('uid_viewer')
      .set(buildViewPayload('uid_owner', 'uid_viewer', { id: 'uid_viewer' }))
  );

  await assertFails(
    viewerDb.collection('users').doc('uid_owner').collection('profile_chat_views').doc('uid_viewer')
      .set(buildViewPayload('uid_owner', 'uid_viewer', { viewerPhotoData: 'a'.repeat(350001) }))
  );

  await assertFails(
    viewerDb.collection('users').doc('uid_owner').collection('profile_chat_views').doc('uid_viewer')
      .set(buildViewPayload('uid_owner', 'uid_viewer', { createdAt: new Date(Date.now() + 3600_000) }))
  );

  await assertSucceeds(
    viewerDb.collection('users').doc('uid_owner').collection('profile_chat_views').doc('uid_viewer')
      .set(buildViewPayload('uid_owner', 'uid_viewer'))
  );

  await assertFails(
    ownerDb.collection('users').doc('uid_owner').collection('profile_chat_views').doc('uid_viewer').update({
      seenByOwner: true,
      viewerName: 'Forged Name',
      updatedAt: pastDate(100),
    })
  );
});
