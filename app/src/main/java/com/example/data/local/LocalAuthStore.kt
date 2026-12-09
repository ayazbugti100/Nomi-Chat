package com.example.data.local

import android.content.Context
import com.example.data.model.ADMIN_GMAIL
import com.example.data.model.isAdminEmail
import com.example.data.model.AdminUserRecord
import com.example.data.model.BAN_REPORT_LIMIT
import com.example.data.model.ChatMessage
import com.example.data.model.ChatThread
import com.example.data.model.CloudTimestamp
import com.example.data.model.DirectoryLookupResult
import com.example.data.model.IncomingMessageAlert
import com.example.data.model.MessageReceiptStatus
import com.example.data.model.ModerationAlert
import com.example.data.model.ProfileChatViewRecord
import com.example.data.model.ProfileVisibilityMode
import com.example.data.model.ReportOutcome
import com.example.data.model.STORY_DURATION_MS
import com.example.data.model.StoryFontStyle
import com.example.data.model.StoryItem
import com.example.data.model.StoryViewRecord
import com.example.data.model.ThemeMode
import com.example.data.model.UserProfile
import com.example.data.repository.NomiChatRepository
import com.example.data.repository.NomiDataSource
import com.example.data.security.PasswordHasher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

sealed interface LocalAuthOutcome {
    data class Success(val username: String) : LocalAuthOutcome
    data class Error(val message: String) : LocalAuthOutcome
    data class Banned(val message: String = "Your ID is banned") : LocalAuthOutcome
}

data class LocalAccountSettings(
    val themeMode: ThemeMode = ThemeMode.LIGHT,
    val notificationsEnabled: Boolean = true,
    val smartAiEnabled: Boolean = true,
    val appLockPinHash: String = ""
)

data class LocalMessageDispatchSnapshot(
    val peerUid: String,
    val peerUsername: String,
    val sentMessage: ChatMessage,
    val senderProfile: UserProfile
)

private fun JSONObject.optCleanString(key: String, fallback: String = ""): String {
    if (isNull(key)) return fallback
    val raw = optString(key, fallback)
    return if (raw.equals("null", ignoreCase = true)) fallback else raw
}

private fun JSONObject.optNullableCleanString(key: String): String? {
    if (isNull(key)) return null
    val raw = optString(key, "")
    return raw.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
}

class LocalAuthStore(val context: Context) {
    companion object {
        private val sharedMutex = Mutex()
        private val sharedChangeTick = MutableStateFlow(0L)
        private val sharedProfileTick = MutableStateFlow(0L)
        private val sharedContactsTick = MutableStateFlow(0L)
        private val sharedMessagesTick = MutableStateFlow(0L)
        private val sharedStoriesTick = MutableStateFlow(0L)
        private val sharedProfileViewsTick = MutableStateFlow(0L)
        private val sharedModerationTick = MutableStateFlow(0L)
        private val sharedIncomingAlerts = MutableSharedFlow<IncomingMessageAlert>(extraBufferCapacity = 64)
        private const val MAX_DELETED_MESSAGE_IDS = 500
    }

    private val file = File(context.applicationContext.filesDir, "nomi_auth_users.json")
    private val retiredUsernamesFile = File(context.applicationContext.filesDir, "nomi_retired_usernames.json")
    private val moderationFile = File(context.applicationContext.filesDir, "nomi_moderation_alerts.json")
    private val mutex: Mutex get() = sharedMutex
    private val changeTick: MutableStateFlow<Long> get() = sharedChangeTick
    private val profileTick: MutableStateFlow<Long> get() = sharedProfileTick
    private val contactsTick: MutableStateFlow<Long> get() = sharedContactsTick
    private val messagesTick: MutableStateFlow<Long> get() = sharedMessagesTick
    private val storiesTick: MutableStateFlow<Long> get() = sharedStoriesTick
    private val profileViewsTick: MutableStateFlow<Long> get() = sharedProfileViewsTick
    private val moderationTick: MutableStateFlow<Long> get() = sharedModerationTick
    private val _incomingAlerts: MutableSharedFlow<IncomingMessageAlert> get() = sharedIncomingAlerts
    val incomingAlerts: Flow<IncomingMessageAlert> = sharedIncomingAlerts.asSharedFlow()

    private fun ensureDefaultAdminAccountUnlocked(root: JSONObject): Boolean {
        val adminUsername = "ayazbugti100"
        val adminUid = "usr_ayazbugti100"
        val adminEmail = "ayazbugti100@gmail.com"
        val existingKey = findAccountKeyByUsernameUnlocked(root, adminUsername)
            ?: findAccountKeyByUsernameUnlocked(root, adminUid)
            ?: findAccountKeyByUsernameUnlocked(root, adminEmail)

        if (existingKey != null) {
            val acc = root.optJSONObject(existingKey) ?: return false
            var modified = false
            if (acc.optString("username", "").isBlank()) {
                acc.put("username", adminUsername)
                modified = true
            }
            if (acc.optString("userId", "").isBlank()) {
                acc.put("userId", adminUid)
                modified = true
            }
            if (acc.optString("displayName", "").isBlank()) {
                acc.put("displayName", "Ayaz Bugti")
                modified = true
            }
            if (acc.optString("email", "").isBlank()) {
                acc.put("email", adminEmail)
                modified = true
            }
            if (!acc.optBoolean("verified", false)) {
                acc.put("verified", true)
                modified = true
            }
            // Seed default password only if missing, preserving any updated password!
            val salt = acc.optString("passwordSalt", "")
            val hash = acc.optString("passwordHash", "")
            if (salt.isBlank() || hash.isBlank()) {
                val newSalt = PasswordHasher.generateSalt()
                val newHash = PasswordHasher.hashPassword("ayazbugti363", newSalt)
                acc.put("passwordSalt", newSalt)
                acc.put("passwordHash", newHash)
                modified = true
            }
            if (!acc.has("accountStatus") || acc.optString("accountStatus", "").isBlank()) {
                acc.put("accountStatus", "active")
                acc.put("bannedByAdmin", false)
                modified = true
            }
            if (!acc.has("settings")) {
                acc.put(
                    "settings",
                    JSONObject().apply {
                        put("themeMode", ThemeMode.LIGHT.name)
                        put("notificationsEnabled", true)
                        put("smartAiEnabled", true)
                        put("appLockPinHash", "")
                    }
                )
                modified = true
            }
            if (modified) {
                root.put(existingKey, acc)
            }
            return modified
        }

        val salt = PasswordHasher.generateSalt()
        val hash = PasswordHasher.hashPassword("ayazbugti363", salt)
        val nowSec = System.currentTimeMillis() / 1000L
        val accountJson = JSONObject().apply {
            put("userId", adminUid)
            put("displayName", "Ayaz Bugti")
            put("username", adminUsername)
            put("email", adminEmail)
            put("bio", "Admin & Founder 💚")
            put("dob", "2000-01-01")
            put("provider", "username")
            put("photoData", JSONObject.NULL)
            put("bannerData", JSONObject.NULL)
            put("profileVisibility", ProfileVisibilityMode.EVERYONE.key)
            put("allowedViewerUids", JSONArray())
            put("maxProfileViewers", 0L)
            put("online", true)
            put("showOnlineStatus", true)
            put("passwordSalt", salt)
            put("passwordHash", hash)
            put("accountStatus", "active")
            put("bannedByAdmin", false)
            put("verified", true)
            put("reportCount", 0L)
            put("createdAtSec", nowSec)
            put("updatedAtSec", nowSec)
            put(
                "settings",
                JSONObject().apply {
                    put("themeMode", ThemeMode.LIGHT.name)
                    put("notificationsEnabled", true)
                    put("smartAiEnabled", true)
                    put("appLockPinHash", "")
                }
            )
            put("contacts", JSONArray())
            put("messages", JSONObject())
            put("deletedIds", JSONArray())
            put("stories", JSONArray())
            put("profileViews", JSONArray())
        }
        root.put(adminUsername, accountJson)
        unretireUsernameUnlocked(adminUsername)
        return true
    }

    private fun readRootUnlocked(): JSONObject {
        val root = if (!file.exists()) {
            JSONObject()
        } else {
            runCatching {
                val raw = file.readText()
                if (raw.isBlank()) JSONObject() else JSONObject(raw)
            }.getOrElse { JSONObject() }
        }
        val modified = ensureDefaultAdminAccountUnlocked(root)
        if (modified) {
            runCatching { file.writeText(root.toString()) }
        }
        return root
    }

    private fun writeRootUnlocked(
        root: JSONObject,
        notifyProfile: Boolean = true,
        notifyContacts: Boolean = true,
        notifyMessages: Boolean = true,
        notifyStories: Boolean = true,
        notifyProfileViews: Boolean = notifyProfile
    ) {
        file.writeText(root.toString())
        changeTick.value = changeTick.value + 1L
        if (notifyProfile) profileTick.value = profileTick.value + 1L
        if (notifyContacts) contactsTick.value = contactsTick.value + 1L
        if (notifyMessages) messagesTick.value = messagesTick.value + 1L
        if (notifyStories) storiesTick.value = storiesTick.value + 1L
        if (notifyProfileViews) profileViewsTick.value = profileViewsTick.value + 1L
    }

    private fun readRetiredUsernamesUnlocked(): MutableSet<String> {
        if (!retiredUsernamesFile.exists()) return mutableSetOf()
        return runCatching {
            val raw = retiredUsernamesFile.readText()
            if (raw.isBlank()) return@runCatching mutableSetOf<String>()
            val arr = JSONArray(raw)
            val set = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val item = NomiChatRepository.normalizeUsername(arr.optString(i))
                if (item.isNotBlank()) set.add(item)
            }
            set
        }.getOrElse { mutableSetOf() }
    }

    private fun retireUsernameUnlocked(username: String) {
        val clean = NomiChatRepository.normalizeUsername(username).take(40)
        if (clean.isBlank()) return
        val retired = readRetiredUsernamesUnlocked()
        if (retired.add(clean)) {
            val arr = JSONArray()
            retired.forEach { arr.put(it) }
            retiredUsernamesFile.writeText(arr.toString())
        }
    }

    private fun unretireUsernameUnlocked(username: String) {
        val clean = NomiChatRepository.normalizeUsername(username).take(40)
        if (clean.isBlank()) return
        val retired = readRetiredUsernamesUnlocked()
        if (retired.remove(clean)) {
            val arr = JSONArray()
            retired.forEach { arr.put(it) }
            retiredUsernamesFile.writeText(arr.toString())
        }
    }

    suspend fun signUpUser(
        fullName: String,
        usernameInput: String,
        dob: String,
        password: String,
        rePassword: String = password,
        uid: String? = null
    ): LocalAuthOutcome = withContext(Dispatchers.IO) {
        val name = fullName.trim().take(60)
        val user = NomiChatRepository.normalizeUsername(usernameInput).take(40)
        val birthDate = dob.trim().take(20)

        if (name.isEmpty() || user.isEmpty() || birthDate.isEmpty() || password.isEmpty() || rePassword.isEmpty()) {
            return@withContext LocalAuthOutcome.Error("Please fill in all fields.")
        }
        if (password != rePassword) {
            return@withContext LocalAuthOutcome.Error("Passwords do not match.")
        }
        if (user.length < 2) {
            return@withContext LocalAuthOutcome.Error("Username must be at least 2 characters.")
        }

        mutex.withLock {
            val root = readRootUnlocked()
            if (findAccountKeyByUsernameUnlocked(root, user) != null) {
                return@withContext LocalAuthOutcome.Error("This username is already taken / already added.")
            }
            unretireUsernameUnlocked(user)

            val salt = PasswordHasher.generateSalt()
            val hash = PasswordHasher.hashPassword(password, salt)
            val nowSec = System.currentTimeMillis() / 1000L

            val accountJson = JSONObject().apply {
                put("userId", uid ?: user)
                put("displayName", name)
                put("username", user)
                put("bio", "Dream Big... 💚")
                put("dob", birthDate)
                put("provider", "username")
                put("photoData", JSONObject.NULL)
                put("bannerData", JSONObject.NULL)
                put("profileVisibility", ProfileVisibilityMode.EVERYONE.key)
                put("allowedViewerUids", JSONArray())
                put("maxProfileViewers", 0L)
                put("online", true)
                put("showOnlineStatus", true)
                put("passwordSalt", salt)
                put("passwordHash", hash)
                put("accountStatus", "active")
                put("reportCount", 0L)
                put("createdAtSec", nowSec)
                put("updatedAtSec", nowSec)
                put(
                    "settings",
                    JSONObject().apply {
                        put("themeMode", ThemeMode.LIGHT.name)
                        put("notificationsEnabled", true)
                        put("smartAiEnabled", true)
                        put("appLockPinHash", "")
                    }
                )
                put("contacts", JSONArray())
                put("messages", JSONObject())
                put("deletedIds", JSONArray())
                put("stories", JSONArray())
                put("profileViews", JSONArray())
            }

            root.put(user, accountJson)
            writeRootUnlocked(root)
            LocalAuthOutcome.Success(user)
        }
    }

    suspend fun returningLogin(
        usernameInput: String,
        password: String
    ): LocalAuthOutcome = withContext(Dispatchers.IO) {
        val user = NomiChatRepository.normalizeUsername(usernameInput).take(40)
        if (user.isEmpty() || password.isEmpty()) {
            return@withContext LocalAuthOutcome.Error("Please enter both username and password.")
        }

        mutex.withLock {
            val root = readRootUnlocked()
            val retired = readRetiredUsernamesUnlocked()
            if (retired.contains(user)) {
                if (user.equals("ayazbugti100", ignoreCase = true)) {
                    unretireUsernameUnlocked("ayazbugti100")
                } else {
                    return@withContext LocalAuthOutcome.Error("Account Not Found")
                }
            }
            var accountKey = findAccountKeyByUsernameUnlocked(root, user)
            if (accountKey == null && (user.equals("ayazbugti100", ignoreCase = true) || user.equals("usr_ayazbugti100", ignoreCase = true))) {
                ensureDefaultAdminAccountUnlocked(root)
                writeRootUnlocked(root)
                accountKey = findAccountKeyByUsernameUnlocked(root, user)
            }
            if (accountKey == null) {
                return@withContext LocalAuthOutcome.Error("Account Not Found")
            }
            val account = root.optJSONObject(accountKey)
                ?: return@withContext LocalAuthOutcome.Error("Account Not Found")
            val salt = account.optString("passwordSalt", "")
            val expectedHash = account.optString("passwordHash", "")
            if (!PasswordHasher.verifyPassword(password, salt, expectedHash)) {
                return@withContext LocalAuthOutcome.Error("Invalid username or password.")
            }
            if (account.optString("accountStatus", "active") == "banned" ||
                account.optBoolean("bannedByAdmin", false)
            ) {
                return@withContext LocalAuthOutcome.Banned("Your account is banned.")
            }
            LocalAuthOutcome.Success(accountKey)
        }
    }

    suspend fun validateActiveSession(activeUsername: String): LocalAuthOutcome = withContext(Dispatchers.IO) {
        val rawIdentifier = activeUsername.trim()
        val cleanUser = NomiChatRepository.normalizeUsername(rawIdentifier).take(40)
        if (rawIdentifier.isEmpty() || cleanUser.isEmpty()) {
            return@withContext LocalAuthOutcome.Error("No active session.")
        }
        mutex.withLock {
            val root = readRootUnlocked()
            val accountKey = findAccountKeyByUsernameUnlocked(root, rawIdentifier)
                ?: findAccountKeyByUsernameUnlocked(root, cleanUser)
                ?: return@withContext LocalAuthOutcome.Error("User not found.")
            val account = root.optJSONObject(accountKey)
                ?: return@withContext LocalAuthOutcome.Error("User not found.")
            if (account.optString("accountStatus", "active") == "banned" ||
                account.optBoolean("bannedByAdmin", false)
            ) {
                return@withContext LocalAuthOutcome.Banned("Your account is banned.")
            }
            LocalAuthOutcome.Success(accountKey)
        }
    }

    suspend fun getAccountSettings(username: String): LocalAccountSettings? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val root = readRootUnlocked()
            val accountKey = findAccountKeyByUsernameUnlocked(root, username) ?: return@withLock null
            val account = root.optJSONObject(accountKey) ?: return@withLock null
            val settingsObj = account.optJSONObject("settings") ?: return@withLock LocalAccountSettings()
            val themeRaw = settingsObj.optString("themeMode", ThemeMode.LIGHT.name)
            val themeMode = ThemeMode.entries.firstOrNull { it.name == themeRaw } ?: ThemeMode.LIGHT
            LocalAccountSettings(
                themeMode = themeMode,
                notificationsEnabled = settingsObj.optBoolean("notificationsEnabled", true),
                smartAiEnabled = settingsObj.optBoolean("smartAiEnabled", true),
                appLockPinHash = settingsObj.optString("appLockPinHash", "")
            )
        }
    }

    suspend fun updateAccountSettings(
        usernameKey: String,
        themeMode: ThemeMode? = null,
        notificationsEnabled: Boolean? = null,
        smartAiEnabled: Boolean? = null,
        appLockPinHash: String? = null
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val root = readRootUnlocked()
            val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock
            val account = root.optJSONObject(accountKey) ?: return@withLock
            val settingsObj = account.optJSONObject("settings") ?: JSONObject()
            themeMode?.let { settingsObj.put("themeMode", it.name) }
            notificationsEnabled?.let { settingsObj.put("notificationsEnabled", it) }
            smartAiEnabled?.let { settingsObj.put("smartAiEnabled", it) }
            appLockPinHash?.let { settingsObj.put("appLockPinHash", it) }
            account.put("settings", settingsObj)
            account.put("updatedAtSec", System.currentTimeMillis() / 1000L)
            root.put(accountKey, account)
            writeRootUnlocked(root)
        }
    }

    private fun findAccountKeyByUsernameUnlocked(root: JSONObject, targetIdentifier: String): String? {
        if (targetIdentifier.isBlank()) return null
        if (root.has(targetIdentifier)) return targetIdentifier
        val normalizedTarget = NomiChatRepository.normalizeUsername(targetIdentifier)
        val trimmedTarget = targetIdentifier.trim()
        val keys = root.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val obj = root.optJSONObject(key) ?: continue
            val uid = obj.optString("userId", "")
            val handle = obj.optString("username", "")
            val email = obj.optString("email", "")
            if (key.equals(trimmedTarget, ignoreCase = true) ||
                (normalizedTarget.isNotBlank() && key.equals(normalizedTarget, ignoreCase = true)) ||
                uid.equals(trimmedTarget, ignoreCase = false) ||
                (normalizedTarget.isNotBlank() && uid.equals(normalizedTarget, ignoreCase = true)) ||
                handle.equals(trimmedTarget, ignoreCase = true) ||
                (normalizedTarget.isNotBlank() && handle.equals(normalizedTarget, ignoreCase = true)) ||
                (email.isNotBlank() && email.equals(trimmedTarget, ignoreCase = true))
            ) {
                return key
            }
        }
        return null
    }

    fun observeProfile(username: String): Flow<UserProfile?> = profileTick.map {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val root = readRootUnlocked()
                val key = findAccountKeyByUsernameUnlocked(root, username) ?: return@withLock null
                val obj = root.optJSONObject(key) ?: return@withLock null
                jsonToUserProfile(obj)
            }
        }
    }.distinctUntilChanged()

    suspend fun setUserPresence(usernameKey: String, online: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val root = readRootUnlocked()
            val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock
            val account = root.optJSONObject(accountKey) ?: return@withLock
            val showOnline = account.optBoolean("showOnlineStatus", true)
            val effectiveOnline = online && showOnline
            if (account.optBoolean("online", false) == effectiveOnline) return@withLock
            account.put("online", effectiveOnline)
            account.put("updatedAtSec", System.currentTimeMillis() / 1000L)
            root.put(accountKey, account)
            writeRootUnlocked(
                root = root,
                notifyProfile = true,
                notifyContacts = true,
                notifyMessages = false,
                notifyStories = false
            )
        }
    }

    private fun canonicalPeerKeyUnlocked(root: JSONObject, obj: JSONObject): String {
        val threadType = obj.optString("threadType", "chat")
        if (threadType != "chat") {
            return "group:${obj.optString("id")}"
        }
        val rawHandle = NomiChatRepository.normalizeUsername(obj.optString("username", ""))
        val rawPeerUid = obj.optString("peerUid", "").trim()
        val resolvedAccKey = findAccountKeyByUsernameUnlocked(root, rawPeerUid)
            ?: findAccountKeyByUsernameUnlocked(root, rawHandle)
        if (!resolvedAccKey.isNullOrBlank()) {
            val accObj = root.optJSONObject(resolvedAccKey)
            val accHandle = NomiChatRepository.normalizeUsername(accObj?.optString("username", "") ?: resolvedAccKey)
            return "acc:${accHandle.ifBlank { resolvedAccKey.lowercase() }}"
        }
        if (rawHandle.isNotBlank()) return "handle:${rawHandle.lowercase()}"
        if (rawPeerUid.isNotBlank()) return "uid:${NomiChatRepository.normalizeUsername(rawPeerUid).ifBlank { rawPeerUid.lowercase() }}"
        return "id:${obj.optString("id")}"
    }

    private fun consolidateDuplicateChatThreadsUnlocked(
        root: JSONObject,
        accountKey: String,
        account: JSONObject
    ): Boolean {
        val contacts = account.optJSONArray("contacts") ?: return false
        if (contacts.length() <= 1) return false

        val deletedArr = account.optJSONArray("deletedIds") ?: JSONArray()
        val deletedSet = HashSet<String>(deletedArr.length())
        for (i in 0 until deletedArr.length()) {
            deletedArr.optString(i).takeIf { it.isNotBlank() }?.let { deletedSet.add(it) }
        }
        val messagesObj = account.optJSONObject("messages") ?: JSONObject()

        val grouped = LinkedHashMap<String, MutableList<JSONObject>>()
        for (i in 0 until contacts.length()) {
            val c = contacts.optJSONObject(i) ?: continue
            val cid = c.optString("id", "")
            if (cid.isBlank()) continue
            val key = canonicalPeerKeyUnlocked(root, c)
            grouped.getOrPut(key) { mutableListOf() }.add(c)
        }

        var consolidated = false
        val dedupedContacts = JSONArray()

        for ((_, group) in grouped) {
            if (group.size == 1) {
                dedupedContacts.put(group.first())
                continue
            }
            consolidated = true

            val primary = group.maxWithOrNull(
                compareBy<JSONObject>(
                    { !deletedSet.contains(it.optString("id", "")) },
                    { (messagesObj.optJSONArray(it.optString("id", ""))?.length() ?: 0) > 0 },
                    { it.optBoolean("pinned", false) },
                    { it.optBoolean("customRenamed", false) },
                    { it.optLong("updatedAtSec", 0L) }
                )
            ) ?: group.first()

            val primaryId = primary.optString("id")
            val mergedMessagesByKey = LinkedHashMap<String, JSONObject>()

            var combinedUnread = 0L
            var anyPinned = primary.optBoolean("pinned", false)
            var anyLocked = primary.optBoolean("locked", false)
            var anyBlocked = primary.optBoolean("blocked", false)
            var allArchived = group.all { it.optBoolean("archived", false) }
            var anyMuted = primary.optBoolean("muted", false)
            var anyCustomRenamed = primary.optBoolean("customRenamed", false)
            var bestPeerUid = primary.optString("peerUid", "")
            var bestHandle = primary.optString("username", "")
            var bestName = primary.optString("name", "")
            var maxUpdatedSec = primary.optLong("updatedAtSec", 0L)
            var hasCall = primary.optBoolean("hasCallHistory", false)
            var latestCallSec = primary.optLong("lastCallAtSec", 0L)
            var latestCallDir = primary.optString("lastCallDirection", "")
            var latestCallTimeLabel = primary.optString("lastCallTimeLabel", "")

            for (entry in group) {
                val cid = entry.optString("id")
                combinedUnread += entry.optLong("unreadCount", 0L)
                anyPinned = anyPinned || entry.optBoolean("pinned", false)
                anyLocked = anyLocked || entry.optBoolean("locked", false)
                anyBlocked = anyBlocked || entry.optBoolean("blocked", false)
                anyMuted = anyMuted || entry.optBoolean("muted", false)
                if (entry.optBoolean("customRenamed", false) && !anyCustomRenamed) {
                    anyCustomRenamed = true
                    bestName = entry.optString("name", bestName)
                }
                if (bestPeerUid.isBlank()) bestPeerUid = entry.optString("peerUid", "")
                if (bestHandle.isBlank()) bestHandle = entry.optString("username", "")
                if (bestName.isBlank()) bestName = entry.optString("name", "")
                val uSec = entry.optLong("updatedAtSec", 0L)
                if (uSec > maxUpdatedSec) maxUpdatedSec = uSec
                if (entry.optBoolean("hasCallHistory", false)) {
                    hasCall = true
                    val cSec = entry.optLong("lastCallAtSec", 0L)
                    if (cSec >= latestCallSec) {
                        latestCallSec = cSec
                        latestCallDir = entry.optString("lastCallDirection", latestCallDir)
                        latestCallTimeLabel = entry.optString("lastCallTimeLabel", latestCallTimeLabel)
                    }
                }

                val arr = messagesObj.optJSONArray(cid)
                if (arr != null) {
                    for (mIdx in 0 until arr.length()) {
                        val m = arr.optJSONObject(mIdx) ?: continue
                        val sMsgId = m.optString("senderMessageId", "")
                        val mId = m.optString("id", "")
                        val dedupeId = when {
                            sMsgId.isNotBlank() -> "s:$sMsgId"
                            mId.isNotBlank() -> "id:$mId"
                            else -> "raw:${m.optString("sender")}_${m.optLong("createdAtSec", 0L)}_${m.optString("text")}"
                        }
                        if (!mergedMessagesByKey.containsKey(dedupeId)) {
                            val clone = JSONObject(m.toString()).apply {
                                put("contactId", primaryId)
                            }
                            mergedMessagesByKey[dedupeId] = clone
                        }
                    }
                }
                if (cid != primaryId) {
                    messagesObj.remove(cid)
                }
            }

            val sortedMessages = mergedMessagesByKey.values.sortedBy { it.optLong("createdAtSec", 0L) }
            val newMsgArr = JSONArray()
            for (m in sortedMessages) {
                newMsgArr.put(m)
                if (m.optString("messageType") == "call") {
                    hasCall = true
                    val mSec = m.optLong("createdAtSec", 0L)
                    if (mSec >= latestCallSec) {
                        latestCallSec = mSec
                        latestCallDir = if (m.optString("sender") == "me") "outgoing" else "incoming"
                        latestCallTimeLabel = m.optString("timeLabel", latestCallTimeLabel)
                    }
                }
            }
            messagesObj.put(primaryId, newMsgArr)

            primary.put("unreadCount", combinedUnread)
            primary.put("pinned", anyPinned)
            primary.put("locked", anyLocked)
            primary.put("blocked", anyBlocked)
            primary.put("archived", allArchived)
            primary.put("muted", anyMuted)
            primary.put("customRenamed", anyCustomRenamed)
            if (bestName.isNotBlank()) primary.put("name", bestName)
            if (bestHandle.isNotBlank()) primary.put("username", bestHandle)
            if (bestPeerUid.isNotBlank()) primary.put("peerUid", bestPeerUid)
            primary.put("hasCallHistory", hasCall)
            primary.put("lastCallDirection", latestCallDir)
            primary.put("lastCallTimeLabel", latestCallTimeLabel)
            primary.put("lastCallAtSec", latestCallSec)

            val lastMsg = sortedMessages.lastOrNull()
            if (lastMsg != null) {
                primary.put("lastMessageText", lastMsg.optString("text", "").take(1000))
                primary.put("lastMessageFromMe", lastMsg.optString("sender") == "me")
                primary.put("lastMessageTimeLabel", lastMsg.optString("timeLabel", ""))
                primary.put("lastMessageReceiptStatus", lastMsg.optString("receiptStatus", MessageReceiptStatus.SENT.key))
                primary.put("lastMessageId", lastMsg.optString("id", ""))
                val lastSec = lastMsg.optLong("createdAtSec", 0L)
                if (lastSec > maxUpdatedSec) maxUpdatedSec = lastSec
            }
            primary.put("updatedAtSec", maxUpdatedSec)

            // Ensure primaryId is not stuck in deletedIds and record redirects for open chats
            val redirects = account.optJSONObject("redirectedContactIds") ?: JSONObject()
            for (entry in group) {
                val cid = entry.optString("id")
                if (cid.isNotBlank() && cid != primaryId) {
                    redirects.put(cid, primaryId)
                    val rKeys = redirects.keys()
                    while (rKeys.hasNext()) {
                        val rk = rKeys.next()
                        if (redirects.optString(rk) == cid) {
                            redirects.put(rk, primaryId)
                        }
                    }
                }
            }
            redirects.remove(primaryId)
            account.put("redirectedContactIds", redirects)

            val keptDeleted = JSONArray()
            for (i in 0 until deletedArr.length()) {
                val dId = deletedArr.optString(i)
                if (dId.isNotBlank() && dId != primaryId) keptDeleted.put(dId)
            }
            account.put("deletedIds", keptDeleted)

            dedupedContacts.put(primary)
        }

        if (consolidated) {
            account.put("contacts", dedupedContacts)
            account.put("messages", messagesObj)
            root.put(accountKey, account)
        }
        return consolidated
    }

    private fun resolveContactIdUnlocked(account: JSONObject, requestedContactId: String): String {
        if (requestedContactId.isBlank()) return requestedContactId
        val contacts = account.optJSONArray("contacts")
        if (contacts != null) {
            for (i in 0 until contacts.length()) {
                if (contacts.optJSONObject(i)?.optString("id") == requestedContactId) {
                    return requestedContactId
                }
            }
        }
        val redirects = account.optJSONObject("redirectedContactIds")
        var current = requestedContactId
        var hops = 0
        while (redirects != null && hops < 8) {
            val next = redirects.optString(current, "")
            if (next.isBlank() || next == current) break
            current = next
            hops++
        }
        return current
    }

    private fun recordDeletedMessageIdsUnlocked(account: JSONObject, ids: Collection<String>) {
        if (ids.isEmpty()) return
        val existing = account.optJSONArray("deletedMessageIds") ?: JSONArray()
        val ordered = LinkedHashSet<String>(existing.length() + ids.size)
        for (i in 0 until existing.length()) {
            existing.optString(i).takeIf { it.isNotBlank() }?.let { ordered.add(it) }
        }
        ids.forEach { if (it.isNotBlank()) ordered.add(it) }
        val bounded = if (ordered.size > MAX_DELETED_MESSAGE_IDS) {
            ordered.toList().takeLast(MAX_DELETED_MESSAGE_IDS)
        } else {
            ordered.toList()
        }
        account.put("deletedMessageIds", JSONArray(bounded))
    }

    private fun readDeletedMessageIdsSetUnlocked(account: JSONObject): HashSet<String> {
        val arr = account.optJSONArray("deletedMessageIds") ?: return HashSet()
        val set = HashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optString(i).takeIf { it.isNotBlank() }?.let { set.add(it) }
        }
        return set
    }

    private fun refreshContactPreviewFromMessagesUnlocked(account: JSONObject, contactId: String) {
        val contacts = account.optJSONArray("contacts") ?: return
        val msgArr = account.optJSONObject("messages")?.optJSONArray(contactId)
        val lastObj = if (msgArr != null && msgArr.length() > 0) {
            msgArr.optJSONObject(msgArr.length() - 1)
        } else null
        for (i in 0 until contacts.length()) {
            val obj = contacts.optJSONObject(i) ?: continue
            if (obj.optString("id") == contactId) {
                if (lastObj != null) {
                    obj.put("lastMessageText", lastObj.optString("text", "").take(1000))
                    obj.put("lastMessageFromMe", lastObj.optString("sender") == "me")
                    obj.put("lastMessageTimeLabel", lastObj.optString("timeLabel", ""))
                    obj.put("lastMessageReceiptStatus", lastObj.optString("receiptStatus", MessageReceiptStatus.SENT.key))
                    obj.put("lastMessageId", lastObj.optString("id", ""))
                } else {
                    obj.put("lastMessageText", "")
                    obj.put("lastMessageFromMe", false)
                    obj.put("lastMessageTimeLabel", "")
                    obj.put("lastMessageReceiptStatus", MessageReceiptStatus.SENT.key)
                    obj.put("lastMessageId", "")
                }
                break
            }
        }
    }

    fun observeContacts(username: String): Flow<List<ChatThread>> = contactsTick.map {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, username) ?: return@withLock emptyList()
                val account = root.optJSONObject(accountKey) ?: return@withLock emptyList()
                if (consolidateDuplicateChatThreadsUnlocked(root, accountKey, account)) {
                    writeRootUnlocked(
                        root = root,
                        notifyProfile = false,
                        notifyContacts = false,
                        notifyMessages = true,
                        notifyStories = false
                    )
                }
                val deletedArr = account.optJSONArray("deletedIds") ?: JSONArray()
                val deletedSet = HashSet<String>(deletedArr.length())
                for (i in 0 until deletedArr.length()) {
                    deletedArr.optString(i).takeIf { it.isNotBlank() }?.let { deletedSet.add(it) }
                }
                val viewerHandle = account.optString("username", username)
                val messagesObj = account.optJSONObject("messages")
                val arr = account.optJSONArray("contacts") ?: return@withLock emptyList()
                val list = mutableListOf<ChatThread>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "")
                    if (id.isNotBlank() && !deletedSet.contains(id)) {
                        var thread = jsonToChatThread(obj)
                        if (!thread.hasCallHistory) {
                            val msgArr = messagesObj?.optJSONArray(id)
                            if (msgArr != null) {
                                for (mIdx in msgArr.length() - 1 downTo 0) {
                                    val mObj = msgArr.optJSONObject(mIdx) ?: continue
                                    if (mObj.optString("messageType") == "call") {
                                        thread = thread.copy(
                                            hasCallHistory = true,
                                            lastCallDirection = if (mObj.optString("sender") == "me") "outgoing" else "incoming",
                                            lastCallTimeLabel = mObj.optString("timeLabel", ""),
                                            lastCallAtSec = mObj.optLong("createdAtSec", 0L)
                                        )
                                        break
                                    }
                                }
                            }
                        }
                        val peerKey = thread.peerUid.ifBlank { thread.username }
                        val peerAccount = findAccountKeyByUsernameUnlocked(root, peerKey)?.let { root.optJSONObject(it) }
                        val realOnline = if (thread.threadType == "chat" && peerAccount != null) {
                            peerAccount.optString("accountStatus", "active") != "banned" &&
                                peerAccount.optBoolean("showOnlineStatus", true) &&
                                peerAccount.optBoolean("online", false)
                        } else {
                            false
                        }
                        val peerDisplayName = if (thread.threadType == "chat" && !thread.customRenamed && peerAccount != null) {
                            peerAccount.optString("displayName").trim().takeIf { it.isNotBlank() }
                        } else null
                        val visibleToViewer = if (thread.threadType == "chat" && peerAccount != null) {
                            canAccountShowProfileTo(peerAccount, username, viewerHandle)
                        } else true
                        val peerBio = if (!visibleToViewer) {
                            ""
                        } else if (thread.threadType == "chat" && peerAccount != null) {
                            peerAccount.optString("bio", "").take(200)
                        } else {
                            thread.bio
                        }
                        val peerPhoto = if (!visibleToViewer) {
                            null
                        } else if (thread.threadType == "chat" && peerAccount != null && !peerAccount.isNull("photoData")) {
                            peerAccount.optString("photoData").takeIf { it.isNotBlank() } ?: thread.photoData
                        } else {
                            thread.photoData
                        }
                        val peerBanner = if (!visibleToViewer) {
                            null
                        } else if (thread.threadType == "chat" && peerAccount != null && !peerAccount.isNull("bannerData")) {
                            peerAccount.optString("bannerData").takeIf { it.isNotBlank() } ?: thread.bannerData
                        } else {
                            thread.bannerData
                        }
                        list.add(
                            thread.copy(
                                name = peerDisplayName ?: thread.name,
                                bio = peerBio,
                                online = realOnline,
                                photoData = peerPhoto,
                                bannerData = peerBanner
                            )
                        )
                    }
                }
                list.sortedByDescending { it.updatedAt?.seconds ?: 0L }
            }
        }
    }.distinctUntilChanged()

    fun observeStories(usernameKey: String): Flow<List<StoryItem>> = storiesTick.map {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val root = readRootUnlocked()
                val nowMs = System.currentTimeMillis()
                val active = mutableListOf<StoryItem>()
                val keys = root.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val acc = root.optJSONObject(key) ?: continue
                    if (acc.optString("accountStatus", "active") == "banned") continue
                    val accName = acc.optString("displayName", key)
                    val accHandle = acc.optString("username", key)
                    val accPhoto = if (acc.isNull("photoData")) null else acc.optString("photoData").takeIf { it.isNotBlank() }
                    val storiesArr = acc.optJSONArray("stories") ?: continue
                    for (i in 0 until storiesArr.length()) {
                        val sObj = storiesArr.optJSONObject(i) ?: continue
                        val exp = sObj.optLong("expiresAtMs", 0L)
                        if (exp > nowMs) {
                            active.add(
                                jsonToStoryItem(
                                    obj = sObj,
                                    fallbackName = accName,
                                    fallbackUsername = accHandle,
                                    fallbackPhoto = accPhoto
                                )
                            )
                        }
                    }
                }
                active.sortedByDescending { it.createdAtMs }
            }
        }
    }.distinctUntilChanged()

    fun observeStoryViews(usernameKey: String, storyId: String): Flow<List<StoryViewRecord>> = storiesTick.map {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val root = readRootUnlocked()
                val keys = root.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val acc = root.optJSONObject(key) ?: continue
                    val storiesArr = acc.optJSONArray("stories") ?: continue
                    for (i in 0 until storiesArr.length()) {
                        val sObj = storiesArr.optJSONObject(i) ?: continue
                        if (sObj.optString("id") == storyId) {
                            val viewsArr = sObj.optJSONArray("views") ?: return@withLock emptyList()
                            return@withLock buildList {
                                for (v in 0 until viewsArr.length()) {
                                    val vObj = viewsArr.optJSONObject(v) ?: continue
                                    val uid = vObj.optString("viewerUid")
                                    if (uid.isBlank()) continue
                                    val vHandle = vObj.optString("viewerUsername", "")
                                    val vAccKey = findAccountKeyByUsernameUnlocked(root, uid)
                                        ?: vHandle.takeIf { it.isNotBlank() }?.let { findAccountKeyByUsernameUnlocked(root, it) }
                                    val vAcc = vAccKey?.let { root.optJSONObject(it) }
                                    val livePhoto = if (vAcc != null && !vAcc.isNull("photoData")) {
                                        vAcc.optString("photoData").takeIf { it.isNotBlank() }
                                    } else {
                                        if (vObj.isNull("viewerPhotoData")) null else vObj.optString("viewerPhotoData").takeIf { it.isNotBlank() }
                                    }
                                    val viewedAtMs = vObj.optLong("viewedAtMs", 0L)
                                    add(
                                        StoryViewRecord(
                                            id = uid,
                                            viewerUid = uid,
                                            viewerName = vAcc?.optString("displayName")?.ifBlank { null }
                                                ?: vObj.optString("viewerName", uid),
                                            viewerUsername = vAcc?.optString("username")?.ifBlank { null }
                                                ?: vObj.optString("viewerUsername", uid),
                                            viewerPhotoData = livePhoto,
                                            liked = vObj.optBoolean("liked", false),
                                            reactionEmoji = vObj.optString("reactionEmoji", ""),
                                            viewedAtMs = viewedAtMs,
                                            updatedAt = CloudTimestamp(viewedAtMs / 1000L, 0)
                                        )
                                    )
                                }
                            }.sortedByDescending { it.viewedAtMs }
                        }
                    }
                }
                emptyList()
            }
        }
    }.distinctUntilChanged()

    suspend fun getStoryById(storyId: String): StoryItem? = withContext(Dispatchers.IO) {
        if (storyId.isBlank()) return@withContext null
        mutex.withLock {
            val root = readRootUnlocked()
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val acc = root.optJSONObject(key) ?: continue
                val storiesArr = acc.optJSONArray("stories") ?: continue
                for (i in 0 until storiesArr.length()) {
                    val sObj = storiesArr.optJSONObject(i) ?: continue
                    if (sObj.optString("id") == storyId) {
                        return@withLock jsonToStoryItem(
                            obj = sObj,
                            fallbackName = acc.optString("displayName", key),
                            fallbackUsername = acc.optString("username", key),
                            fallbackPhoto = if (acc.isNull("photoData")) null else acc.optString("photoData").takeIf { it.isNotBlank() }
                        )
                    }
                }
            }
            null
        }
    }

    suspend fun postStory(
        usernameKey: String,
        mediaData: String,
        caption: String = "",
        storyFont: String = StoryFontStyle.NOTO_NASTALIQ.key,
        mediaType: String = "image",
        musicTag: String = "",
        overlayText: String = "",
        overlayColorHex: Long = 0xFFFFFFFFL,
        overlayYFraction: Double = 0.5,
        overlayXFraction: Double = 0.5,
        stickersJson: String = "",
        drawingJson: String = "",
        cropMode: String = "crop",
        rotationDegrees: Long = 0L,
        createdAtMs: Long = System.currentTimeMillis()
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(mediaData.isNotBlank() && mediaData.length <= 1_200_000) { "Story media is invalid or too large." }
            val cleanCaption = caption.trim().take(140)
            val normalizedFont = StoryFontStyle.fromKey(storyFont).key
            val cleanMediaType = when (mediaType) {
                "video", "audio", "text" -> mediaType
                else -> "image"
            }
            val cleanCrop = if (cropMode == "fit") "fit" else "crop"
            val cleanRotation = when (rotationDegrees) {
                90L, 180L, 270L -> rotationDegrees
                else -> 0L
            }
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey)
                    ?: throw IllegalStateException("Account not found.")
                val account = root.optJSONObject(accountKey)
                    ?: throw IllegalStateException("Account not found.")
                val resolvedUserId = account.optString("userId", accountKey).ifBlank { accountKey }
                val storyId = "st_${UUID.randomUUID().toString().take(10)}"
                val expiresAtMs = createdAtMs + STORY_DURATION_MS
                val authorPhoto = if (account.isNull("photoData")) null else account.optString("photoData").takeIf { it.isNotBlank() }

                val existingStories = account.optJSONArray("stories") ?: JSONArray()
                val nowMs = System.currentTimeMillis()
                val keptStories = JSONArray()
                val newObj = JSONObject().apply {
                    put("id", storyId)
                    put("userId", resolvedUserId)
                    put("authorName", account.optString("displayName", accountKey).take(60))
                    put("authorUsername", account.optString("username", accountKey).take(40))
                    if (authorPhoto != null) put("authorPhotoData", authorPhoto) else put("authorPhotoData", JSONObject.NULL)
                    put("mediaData", mediaData)
                    put("mediaType", cleanMediaType)
                    put("caption", cleanCaption)
                    put("storyFont", normalizedFont)
                    put("musicTag", musicTag.trim().take(80))
                    put("overlayText", overlayText.trim().take(140))
                    put("overlayColorHex", overlayColorHex)
                    put("overlayYFraction", overlayYFraction.coerceIn(0.0, 1.0))
                    put("overlayXFraction", overlayXFraction.coerceIn(0.0, 1.0))
                    put("stickersJson", stickersJson.take(4000))
                    put("drawingJson", drawingJson.take(24000))
                    put("cropMode", cleanCrop)
                    put("rotationDegrees", cleanRotation)
                    put("viewedByUids", JSONArray())
                    put("likedByUids", JSONArray())
                    put("views", JSONArray())
                    put("createdAtMs", createdAtMs)
                    put("expiresAtMs", expiresAtMs)
                }
                keptStories.put(newObj)
                for (i in 0 until existingStories.length()) {
                    val item = existingStories.optJSONObject(i) ?: continue
                    if (item.optLong("expiresAtMs", 0L) > nowMs) {
                        keptStories.put(item)
                    }
                }
                account.put("stories", keptStories)
                root.put(accountKey, account)
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = false,
                    notifyMessages = false,
                    notifyStories = true
                )
                storyId
            }
        }
    }

    suspend fun recordStoryView(viewerUsernameKey: String, storyId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (storyId.isBlank()) return@runCatching
            mutex.withLock {
                val root = readRootUnlocked()
                val viewerKey = findAccountKeyByUsernameUnlocked(root, viewerUsernameKey) ?: return@runCatching
                val viewerAcc = root.optJSONObject(viewerKey) ?: return@runCatching
                val viewerName = viewerAcc.optString("displayName", viewerKey).take(60)
                val viewerHandle = viewerAcc.optString("username", viewerKey).take(40)
                val viewerPhoto = if (viewerAcc.isNull("photoData")) null else viewerAcc.optString("photoData").takeIf { it.isNotBlank() }

                val keys = root.keys()
                while (keys.hasNext()) {
                    val ownerKey = keys.next()
                    val ownerAcc = root.optJSONObject(ownerKey) ?: continue
                    val storiesArr = ownerAcc.optJSONArray("stories") ?: continue
                    for (i in 0 until storiesArr.length()) {
                        val sObj = storiesArr.optJSONObject(i) ?: continue
                        if (sObj.optString("id") == storyId) {
                            if (ownerKey == viewerKey) return@runCatching
                            val viewedArr = sObj.optJSONArray("viewedByUids") ?: JSONArray()
                            var alreadyInViewed = false
                            for (j in 0 until viewedArr.length()) {
                                if (viewedArr.optString(j) == viewerKey) {
                                    alreadyInViewed = true
                                    break
                                }
                            }
                            if (!alreadyInViewed) {
                                viewedArr.put(viewerKey)
                                sObj.put("viewedByUids", viewedArr)
                            }
                            val viewsArr = sObj.optJSONArray("views") ?: JSONArray()
                            var existingViewObj: JSONObject? = null
                            for (v in 0 until viewsArr.length()) {
                                val vObj = viewsArr.optJSONObject(v) ?: continue
                                if (vObj.optString("viewerUid") == viewerKey) {
                                    existingViewObj = vObj
                                    break
                                }
                            }
                            if (existingViewObj == null) {
                                viewsArr.put(
                                    JSONObject().apply {
                                        put("viewerUid", viewerKey)
                                        put("viewerName", viewerName)
                                        put("viewerUsername", viewerHandle)
                                        if (viewerPhoto != null) put("viewerPhotoData", viewerPhoto) else put("viewerPhotoData", JSONObject.NULL)
                                        put("liked", false)
                                        put("reactionEmoji", "")
                                        put("viewedAtMs", System.currentTimeMillis())
                                    }
                                )
                                sObj.put("views", viewsArr)
                            }
                            ownerAcc.put("stories", storiesArr)
                            root.put(ownerKey, ownerAcc)
                            writeRootUnlocked(
                                root = root,
                                notifyProfile = false,
                                notifyContacts = false,
                                notifyMessages = false,
                                notifyStories = true
                            )
                            return@runCatching
                        }
                    }
                }
            }
        }
    }

    suspend fun reactToStory(
        viewerUsernameKey: String,
        storyId: String,
        liked: Boolean? = null,
        reactionEmoji: String? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (storyId.isBlank()) return@runCatching
            mutex.withLock {
                val root = readRootUnlocked()
                val viewerKey = findAccountKeyByUsernameUnlocked(root, viewerUsernameKey) ?: return@runCatching
                val viewerAcc = root.optJSONObject(viewerKey) ?: return@runCatching
                val viewerName = viewerAcc.optString("displayName", viewerKey).take(60)
                val viewerHandle = viewerAcc.optString("username", viewerKey).take(40)
                val viewerPhoto = if (viewerAcc.isNull("photoData")) null else viewerAcc.optString("photoData").takeIf { it.isNotBlank() }

                val keys = root.keys()
                while (keys.hasNext()) {
                    val ownerKey = keys.next()
                    val ownerAcc = root.optJSONObject(ownerKey) ?: continue
                    val storiesArr = ownerAcc.optJSONArray("stories") ?: continue
                    for (i in 0 until storiesArr.length()) {
                        val sObj = storiesArr.optJSONObject(i) ?: continue
                        if (sObj.optString("id") == storyId) {
                            val viewsArr = sObj.optJSONArray("views") ?: JSONArray()
                            var existingViewObj: JSONObject? = null
                            for (v in 0 until viewsArr.length()) {
                                val vObj = viewsArr.optJSONObject(v) ?: continue
                                if (vObj.optString("viewerUid") == viewerKey) {
                                    existingViewObj = vObj
                                    break
                                }
                            }
                            if (existingViewObj == null) {
                                existingViewObj = JSONObject().apply {
                                    put("viewerUid", viewerKey)
                                    put("viewerName", viewerName)
                                    put("viewerUsername", viewerHandle)
                                    if (viewerPhoto != null) put("viewerPhotoData", viewerPhoto) else put("viewerPhotoData", JSONObject.NULL)
                                    put("liked", liked ?: false)
                                    put("reactionEmoji", reactionEmoji.orEmpty().take(16))
                                    put("viewedAtMs", System.currentTimeMillis())
                                }
                                viewsArr.put(existingViewObj)
                            } else {
                                if (liked != null) existingViewObj.put("liked", liked)
                                if (reactionEmoji != null) existingViewObj.put("reactionEmoji", reactionEmoji.take(16))
                            }
                            sObj.put("views", viewsArr)

                            if (liked != null) {
                                val likedArr = sObj.optJSONArray("likedByUids") ?: JSONArray()
                                val nextLiked = JSONArray()
                                var found = false
                                for (k in 0 until likedArr.length()) {
                                    val uid = likedArr.optString(k)
                                    if (uid == viewerKey) {
                                        found = true
                                        if (liked) nextLiked.put(uid)
                                    } else if (uid.isNotBlank()) {
                                        nextLiked.put(uid)
                                    }
                                }
                                if (liked && !found) nextLiked.put(viewerKey)
                                sObj.put("likedByUids", nextLiked)
                            }
                            ownerAcc.put("stories", storiesArr)
                            root.put(ownerKey, ownerAcc)
                            writeRootUnlocked(
                                root = root,
                                notifyProfile = false,
                                notifyContacts = false,
                                notifyMessages = false,
                                notifyStories = true
                            )
                            return@runCatching
                        }
                    }
                }
            }
        }
    }

    suspend fun replyToStory(
        usernameKey: String,
        story: StoryItem,
        replyText: String
    ): Result<Unit> {
        val cleanReply = replyText.trim().take(2000)
        if (cleanReply.isBlank()) return Result.success(Unit)
        val existingContactId = withContext(Dispatchers.IO) {
            mutex.withLock {
                val root = readRootUnlocked()
                val accKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock null
                val acc = root.optJSONObject(accKey) ?: return@withLock null
                val contacts = acc.optJSONArray("contacts") ?: return@withLock null
                val storyNormAuthor = NomiChatRepository.normalizeUsername(story.authorUsername)
                for (i in 0 until contacts.length()) {
                    val c = contacts.optJSONObject(i) ?: continue
                    if (c.optString("threadType", "chat") != "chat") continue
                    val cNormUser = NomiChatRepository.normalizeUsername(c.optString("username", ""))
                    val cPeerUid = c.optString("peerUid", "")
                    if ((story.userId.isNotBlank() && cPeerUid == story.userId) ||
                        (storyNormAuthor.isNotBlank() && (cNormUser == storyNormAuthor || NomiChatRepository.normalizeUsername(cPeerUid) == storyNormAuthor))
                    ) {
                        return@withLock c.optString("id")
                    }
                }
                null
            }
        }
        val targetContactId = existingContactId ?: addContact(
            usernameKey = usernameKey,
            name = story.authorName.ifBlank { story.authorUsername },
            contactUsername = story.authorUsername,
            phone = "",
            threadType = "chat",
            peerUid = story.userId,
            isRegisteredPeer = story.userId.isNotBlank()
        ).getOrElse { return Result.failure(it) }

        val storySnippet = when {
            story.caption.isNotBlank() -> "Story: ${story.caption.take(80)}"
            story.overlayText.isNotBlank() -> "Story: ${story.overlayText.take(80)}"
            story.mediaType == "video" -> "Story: 🎬 Video"
            story.mediaType == "audio" -> "Story: 🎵 Audio"
            else -> "Story: 📷 Photo"
        }

        return sendMessage(
            usernameKey = usernameKey,
            contactId = targetContactId,
            sender = "me",
            text = cleanReply,
            aiGenerated = false,
            replyToText = storySnippet,
            replyToSender = story.authorName.ifBlank { story.authorUsername },
            replyToMessageId = story.id
        )
    }

    suspend fun deleteStory(usernameKey: String, storyId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock
                val account = root.optJSONObject(accountKey) ?: return@withLock
                val existingStories = account.optJSONArray("stories") ?: return@withLock
                val kept = JSONArray()
                var changed = false
                for (i in 0 until existingStories.length()) {
                    val item = existingStories.optJSONObject(i) ?: continue
                    if (item.optString("id") == storyId) {
                        changed = true
                    } else {
                        kept.put(item)
                    }
                }
                if (changed) {
                    account.put("stories", kept)
                    root.put(accountKey, account)
                    writeRootUnlocked(
                        root = root,
                        notifyProfile = false,
                        notifyContacts = false,
                        notifyMessages = false,
                        notifyStories = true
                    )
                }
            }
        }
    }

    suspend fun purgeExpiredStories(usernameKey: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val root = readRootUnlocked()
            val nowMs = System.currentTimeMillis()
            var anyChanged = false
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val acc = root.optJSONObject(key) ?: continue
                val existingStories = acc.optJSONArray("stories") ?: continue
                val kept = JSONArray()
                var accChanged = false
                for (i in 0 until existingStories.length()) {
                    val item = existingStories.optJSONObject(i) ?: continue
                    if (item.optLong("expiresAtMs", 0L) > nowMs) {
                        kept.put(item)
                    } else {
                        accChanged = true
                    }
                }
                if (accChanged) {
                    acc.put("stories", kept)
                    root.put(key, acc)
                    anyChanged = true
                }
            }
            if (anyChanged) {
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = false,
                    notifyMessages = false,
                    notifyStories = true
                )
            }
        }
    }

    fun observeMessages(username: String, contactId: String): Flow<List<ChatMessage>> = messagesTick.map {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, username) ?: return@withLock emptyList()
                val account = root.optJSONObject(accountKey) ?: return@withLock emptyList()
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val msgsObj = account.optJSONObject("messages") ?: return@withLock emptyList()
                val arr = msgsObj.optJSONArray(effectiveContactId)
                    ?: msgsObj.optJSONArray(contactId)
                    ?: return@withLock emptyList()
                val nowMs = System.currentTimeMillis()
                val list = mutableListOf<ChatMessage>()
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { obj ->
                        val msg = jsonToChatMessage(obj)
                        if (msg.expiresAtMs <= 0L || msg.expiresAtMs > nowMs) {
                            list.add(msg)
                        }
                    }
                }
                list
            }
        }
    }.distinctUntilChanged()

    suspend fun updateProfile(
        usernameKey: String,
        displayName: String? = null,
        newUsername: String? = null,
        bio: String? = null,
        dob: String? = null,
        photoData: String? = null,
        bannerData: String? = null
    ): Result<String?> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val currentKey = findAccountKeyByUsernameUnlocked(root, usernameKey)
                    ?: throw IllegalStateException("User not found.")
                val account = root.optJSONObject(currentKey)
                    ?: throw IllegalStateException("User not found.")

                displayName?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    require(it.length <= 60) { "Display name must be 60 characters or fewer." }
                    account.put("displayName", it)
                }

                var movedUsername: String? = null
                val previousStoredUsername = NomiChatRepository.normalizeUsername(account.optString("username", currentKey))
                newUsername?.let { rawHandle ->
                    val nextUsername = NomiChatRepository.normalizeUsername(rawHandle).take(40)
                    require(nextUsername.isNotEmpty()) { "Invalid username." }
                    require(nextUsername.length in 2..40) { "Username must be between 2 and 40 characters." }
                    val isChanging = nextUsername != currentKey && nextUsername != previousStoredUsername
                    if (isChanging && findAccountKeyByUsernameUnlocked(root, nextUsername) != null) {
                        throw IllegalStateException("This username is already taken / already added.")
                    }
                    unretireUsernameUnlocked(nextUsername)
                    account.put("username", nextUsername)
                    account.put("userId", nextUsername)
                    if (nextUsername != currentKey) {
                        val contacts = account.optJSONArray("contacts")
                        if (contacts != null) {
                            for (i in 0 until contacts.length()) {
                                contacts.optJSONObject(i)?.put("userId", nextUsername)
                            }
                        }
                        val messagesObj = account.optJSONObject("messages")
                        if (messagesObj != null) {
                            val msgKeys = messagesObj.keys()
                            while (msgKeys.hasNext()) {
                                val cId = msgKeys.next()
                                val arr = messagesObj.optJSONArray(cId) ?: continue
                                for (i in 0 until arr.length()) {
                                    arr.optJSONObject(i)?.put("userId", nextUsername)
                                }
                            }
                        }
                        movedUsername = nextUsername
                    }
                }

                bio?.trim()?.let {
                    require(it.length <= 200) { "Bio must be 200 characters or fewer." }
                    account.put("bio", it)
                }
                dob?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    require(it.length in 4..20) { "Date of birth must be formatted cleanly (e.g., 2000-01-01)." }
                    account.put("dob", it)
                }
                photoData?.let {
                    require(it.length <= 160000) { "Profile photo is too large." }
                    account.put("photoData", it)
                }
                bannerData?.let {
                    require(it.length <= 160000) { "Profile banner is too large." }
                    account.put("bannerData", it)
                }
                account.put("updatedAtSec", System.currentTimeMillis() / 1000L)

                val finalDisplayName = account.optString("displayName", "")
                val finalUsername = account.optString("username", currentKey)
                val finalBio = account.optString("bio", "")
                val finalPhotoData = if (account.isNull("photoData")) null else account.optString("photoData").takeIf { it.isNotBlank() }
                val finalBannerData = if (account.isNull("bannerData")) null else account.optString("bannerData").takeIf { it.isNotBlank() }

                if (movedUsername != null) {
                    retireUsernameUnlocked(currentKey)
                    if (previousStoredUsername.isNotBlank() && previousStoredUsername != movedUsername) {
                        retireUsernameUnlocked(previousStoredUsername)
                    }
                    root.remove(currentKey)
                    root.put(movedUsername!!, account)
                } else {
                    root.put(currentKey, account)
                }

                // Propagate updated displayName/username/bio/photoData/bannerData to permitted peer contacts on other local accounts
                val allAccountKeys = root.keys()
                while (allAccountKeys.hasNext()) {
                    val otherKey = allAccountKeys.next()
                    if (otherKey == finalUsername) continue
                    val otherAccount = root.optJSONObject(otherKey) ?: continue
                    val otherUsername = otherAccount.optString("username", otherKey)
                    val visibleToOther = canAccountShowProfileTo(account, otherKey, otherUsername)
                    val otherContacts = otherAccount.optJSONArray("contacts") ?: continue
                    var changed = false
                    for (i in 0 until otherContacts.length()) {
                        val c = otherContacts.optJSONObject(i) ?: continue
                        if (c.optString("threadType", "chat") == "chat" &&
                            (c.optString("peerUid") == currentKey || c.optString("username") == currentKey)
                        ) {
                            if (finalDisplayName.isNotBlank() && !c.optBoolean("customRenamed", false)) {
                                c.put("name", finalDisplayName)
                            }
                            c.put("username", finalUsername)
                            if (c.optString("phone").startsWith("@") || c.optString("phone").isBlank()) {
                                c.put("phone", "@$finalUsername")
                            }
                            if (visibleToOther) {
                                c.put("bio", finalBio)
                                if (finalPhotoData != null) c.put("photoData", finalPhotoData) else c.put("photoData", JSONObject.NULL)
                                if (finalBannerData != null) c.put("bannerData", finalBannerData) else c.put("bannerData", JSONObject.NULL)
                            } else {
                                c.put("bio", "")
                                c.put("photoData", JSONObject.NULL)
                                c.put("bannerData", JSONObject.NULL)
                            }
                            c.put("peerUid", finalUsername)
                            c.put("isRegisteredPeer", true)
                            changed = true
                        }
                    }
                    if (changed) {
                        root.put(otherKey, otherAccount)
                    }
                }

                writeRootUnlocked(
                    root = root,
                    notifyProfile = true,
                    notifyContacts = true,
                    notifyMessages = false,
                    notifyStories = true
                )
                movedUsername
            }
        }
    }

    suspend fun updatePrivacySettings(
        usernameKey: String,
        profileVisibility: String,
        allowedViewerUids: List<String>,
        maxProfileViewers: Long,
        showOnlineStatus: Boolean = true
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanVisibility = ProfileVisibilityMode.fromKey(profileVisibility).key
            val cleanAllowed = allowedViewerUids
                .map { it.trim() }
                .filter { it.isNotBlank() && it.length <= 128 }
                .distinct()
                .take(500)
            val cleanMax = maxProfileViewers.coerceIn(0L, 500L)
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey)
                    ?: throw IllegalStateException("Account not found.")
                val account = root.optJSONObject(accountKey)
                    ?: throw IllegalStateException("Account not found.")

                account.put("profileVisibility", cleanVisibility)
                account.put("allowedViewerUids", JSONArray(cleanAllowed))
                account.put("maxProfileViewers", cleanMax)
                account.put("showOnlineStatus", showOnlineStatus)
                account.put("online", showOnlineStatus)
                account.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                root.put(accountKey, account)

                val ownerHandle = account.optString("username", accountKey)
                val ownerBio = account.optString("bio", "")
                val ownerPhoto = if (account.isNull("photoData")) null else account.optString("photoData").takeIf { it.isNotBlank() }
                val ownerBanner = if (account.isNull("bannerData")) null else account.optString("bannerData").takeIf { it.isNotBlank() }

                val allKeys = root.keys()
                while (allKeys.hasNext()) {
                    val otherKey = allKeys.next()
                    if (otherKey == accountKey) continue
                    val otherAccount = root.optJSONObject(otherKey) ?: continue
                    val otherUsername = otherAccount.optString("username", otherKey)
                    val visibleToOther = canAccountShowProfileTo(account, otherKey, otherUsername)
                    val otherContacts = otherAccount.optJSONArray("contacts") ?: continue
                    var changed = false
                    for (i in 0 until otherContacts.length()) {
                        val c = otherContacts.optJSONObject(i) ?: continue
                        if (c.optString("threadType", "chat") == "chat" &&
                            (c.optString("peerUid") == accountKey || c.optString("username") == ownerHandle)
                        ) {
                            if (visibleToOther) {
                                c.put("bio", ownerBio)
                                if (ownerPhoto != null) c.put("photoData", ownerPhoto) else c.put("photoData", JSONObject.NULL)
                                if (ownerBanner != null) c.put("bannerData", ownerBanner) else c.put("bannerData", JSONObject.NULL)
                            } else {
                                c.put("bio", "")
                                c.put("photoData", JSONObject.NULL)
                                c.put("bannerData", JSONObject.NULL)
                            }
                            c.put("online", showOnlineStatus)
                            changed = true
                        }
                    }
                    if (changed) {
                        root.put(otherKey, otherAccount)
                    }
                }

                writeRootUnlocked(
                    root = root,
                    notifyProfile = true,
                    notifyContacts = true,
                    notifyMessages = false,
                    notifyStories = false
                )
            }
        }
    }

    suspend fun changePassword(
        usernameKey: String,
        currentPassword: String,
        newPassword: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(newPassword.length in 6..128) { "New password must be between 6 and 128 characters." }
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey)
                    ?: throw IllegalStateException("Account not found.")
                val account = root.optJSONObject(accountKey)
                    ?: throw IllegalStateException("Account not found.")
                val existingSalt = account.optString("passwordSalt", "")
                val existingHash = account.optString("passwordHash", "")
                if (existingSalt.isNotBlank() && existingHash.isNotBlank()) {
                    require(currentPassword.isNotEmpty()) { "Enter your current password." }
                    if (!PasswordHasher.verifyPassword(currentPassword, existingSalt, existingHash)) {
                        throw IllegalArgumentException("Current password is incorrect.")
                    }
                }
                val newSalt = PasswordHasher.generateSalt()
                val newHash = PasswordHasher.hashPassword(newPassword, newSalt)
                account.put("passwordSalt", newSalt)
                account.put("passwordHash", newHash)
                account.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                root.put(accountKey, account)
                writeRootUnlocked(
                    root = root,
                    notifyProfile = true,
                    notifyContacts = false,
                    notifyMessages = false,
                    notifyStories = false
                )
            }
        }
    }

    suspend fun refreshUserData(usernameKey: String): Result<Unit> = runCatching {
        purgeExpiredStories(usernameKey)
        changeTick.value = changeTick.value + 1L
        profileTick.value = profileTick.value + 1L
        contactsTick.value = contactsTick.value + 1L
        messagesTick.value = messagesTick.value + 1L
        storiesTick.value = storiesTick.value + 1L
    }

    suspend fun lookupUserByUsername(
        usernameInput: String,
        viewerUserId: String = ""
    ): Result<DirectoryLookupResult?> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanHandle = NomiChatRepository.exactUsernameOrNull(usernameInput) ?: return@runCatching null
            mutex.withLock {
                val retired = readRetiredUsernamesUnlocked()
                if (retired.contains(cleanHandle)) return@runCatching null
                val root = readRootUnlocked()
                val key = findAccountKeyByUsernameUnlocked(root, cleanHandle) ?: return@runCatching null
                val obj = root.optJSONObject(key) ?: return@runCatching null
                val storedUsername = obj.optString("username", key)
                if (!storedUsername.equals(cleanHandle, ignoreCase = true)) return@runCatching null
                val viewerAccount = if (viewerUserId.isNotBlank()) {
                    findAccountKeyByUsernameUnlocked(root, viewerUserId)?.let { root.optJSONObject(it) }
                } else null
                val viewerUsername = viewerAccount?.optString("username", viewerUserId).orEmpty()
                val visible = canAccountShowProfileTo(obj, viewerUserId, viewerUsername)
                val rawBio = if (visible) obj.optString("bio", "") else ""
                val rawPhoto = if (visible && !obj.isNull("photoData")) {
                    obj.optString("photoData").takeIf { it.isNotBlank() }
                } else null
                val rawBanner = if (visible && !obj.isNull("bannerData")) {
                    obj.optString("bannerData").takeIf { it.isNotBlank() }
                } else null
                DirectoryLookupResult(
                    username = storedUsername,
                    displayName = obj.optString("displayName", storedUsername),
                    ownerUid = key,
                    bio = rawBio,
                    photoData = rawPhoto,
                    bannerData = rawBanner,
                    accountStatus = obj.optString("accountStatus", "active")
                )
            }
        }
    }

    suspend fun addContact(
        usernameKey: String,
        name: String,
        contactUsername: String,
        phone: String,
        threadType: String,
        peerUid: String = "",
        isRegisteredPeer: Boolean = false,
        peerPhotoDataOverride: String? = null,
        peerBioOverride: String = ""
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey)
                    ?: throw IllegalStateException("Account not found.")
                val account = root.optJSONObject(accountKey)
                    ?: throw IllegalStateException("Account not found.")
                val validType = if (threadType == "group") "group" else "chat"
                val rawHandle = contactUsername.trim().removePrefix("@")
                val nowSec = System.currentTimeMillis() / 1000L
                val contactId = "c_${UUID.randomUUID().toString().take(8)}"

                val cleanHandle: String
                val resolvedPeerUid: String
                val resolvedIsPeer: Boolean
                val peerOnline: Boolean
                val peerBio: String
                val peerPhotoData: String?
                val peerBannerData: String?
                val finalName: String
                val peerAccountStatus: String

                if (validType == "chat") {
                    cleanHandle = NomiChatRepository.parseProfileLookupInput(contactUsername)?.username
                        ?.takeIf { it.isNotBlank() }
                        ?: NomiChatRepository.exactUsernameOrNull(contactUsername)
                        ?: throw IllegalStateException("Account Not Found")
                    val retired = readRetiredUsernamesUnlocked()
                    if (retired.contains(cleanHandle)) {
                        throw IllegalStateException("Account Not Found")
                    }
                    val foundKey = findAccountKeyByUsernameUnlocked(root, cleanHandle)
                    if (foundKey != null) {
                        if (foundKey == accountKey) {
                            throw IllegalStateException("You cannot add your own username.")
                        }
                        val candidateObj = root.optJSONObject(foundKey)
                        if (candidateObj == null ||
                            !candidateObj.optString("username", foundKey).equals(cleanHandle, ignoreCase = true)
                        ) {
                            throw IllegalStateException("Account Not Found")
                        }
                        resolvedPeerUid = foundKey
                        resolvedIsPeer = true
                        val registeredPeerDisplayName = candidateObj.optString("displayName").trim()
                        peerAccountStatus = candidateObj.optString("accountStatus", "active")
                        peerOnline = candidateObj.optBoolean("showOnlineStatus", true) &&
                            candidateObj.optBoolean("online", false) &&
                            peerAccountStatus != "banned"
                        val viewerHandle = account.optString("username", usernameKey)
                        val visible = canAccountShowProfileTo(candidateObj, usernameKey, viewerHandle)
                        peerBio = if (visible) {
                            candidateObj.optString("bio", "").ifBlank { peerBioOverride }.take(200)
                        } else ""
                        peerPhotoData = if (visible && !candidateObj.isNull("photoData")) {
                            candidateObj.optString("photoData").takeIf { it.isNotBlank() } ?: peerPhotoDataOverride
                        } else if (visible) {
                            peerPhotoDataOverride?.takeIf { it.isNotBlank() }
                        } else null
                        peerBannerData = if (visible && !candidateObj.isNull("bannerData")) {
                            candidateObj.optString("bannerData").takeIf { it.isNotBlank() }
                        } else null
                        finalName = registeredPeerDisplayName.ifBlank { name.trim() }.ifBlank { cleanHandle }.take(60)
                    } else if (isRegisteredPeer && peerUid.isNotBlank()) {
                        val selfHandle = account.optString("username", usernameKey)
                        if (peerUid == accountKey ||
                            (selfHandle.isNotBlank() && selfHandle.equals(cleanHandle, ignoreCase = true))
                        ) {
                            throw IllegalStateException("You cannot add your own username.")
                        }
                        resolvedPeerUid = peerUid.trim()
                        resolvedIsPeer = true
                        peerAccountStatus = "active"
                        peerOnline = false
                        peerBio = peerBioOverride.trim().take(200)
                        peerPhotoData = peerPhotoDataOverride?.takeIf { it.isNotBlank() }
                        peerBannerData = null
                        finalName = name.trim().ifBlank { cleanHandle }.take(60)
                    } else {
                        throw IllegalStateException("Account Not Found")
                    }
                } else {
                    cleanHandle = NomiChatRepository.normalizeUsername(rawHandle.ifBlank { name })
                        .ifBlank { "nomigroup" }.take(40)
                    resolvedPeerUid = peerUid
                    resolvedIsPeer = isRegisteredPeer
                    peerAccountStatus = "active"
                    peerOnline = false
                    peerBio = ""
                    peerPhotoData = null
                    peerBannerData = null
                    finalName = name.trim().ifBlank { cleanHandle }.take(60)
                    require(finalName.isNotEmpty()) { "Group name cannot be empty." }
                }
                val cleanPhone = phone.trim().ifBlank { "@$cleanHandle" }.take(30)

                val existingContacts = account.optJSONArray("contacts") ?: JSONArray()
                for (i in 0 until existingContacts.length()) {
                    val existingObj = existingContacts.optJSONObject(i) ?: continue
                    val eType = existingObj.optString("threadType", "chat")
                    val eNorm = NomiChatRepository.normalizeUsername(existingObj.optString("username", ""))
                    val ePeerUid = existingObj.optString("peerUid", "")
                    val ePeerNorm = NomiChatRepository.normalizeUsername(ePeerUid)
                    val matchesPeer = validType == "chat" && eType == "chat" && (
                        (eNorm.isNotBlank() && eNorm.equals(cleanHandle, ignoreCase = true)) ||
                            (resolvedPeerUid.isNotBlank() && (ePeerUid == resolvedPeerUid || ePeerNorm.equals(cleanHandle, ignoreCase = true)))
                        )
                    if (matchesPeer) {
                        val existingId = existingObj.optString("id")
                        if (!existingObj.optBoolean("customRenamed", false)) {
                            existingObj.put("name", finalName)
                        }
                        existingObj.put("username", cleanHandle)
                        existingObj.put("bio", peerBio)
                        if (peerPhotoData != null) {
                            existingObj.put("photoData", peerPhotoData)
                        } else {
                            existingObj.put("photoData", JSONObject.NULL)
                        }
                        if (peerBannerData != null) {
                            existingObj.put("bannerData", peerBannerData)
                        } else {
                            existingObj.put("bannerData", JSONObject.NULL)
                        }
                        existingObj.put("peerUid", resolvedPeerUid)
                        existingObj.put("isRegisteredPeer", resolvedIsPeer)
                        existingObj.put("online", peerOnline)
                        existingObj.put("accountStatus", peerAccountStatus)
                        existingObj.put("updatedAtSec", nowSec)
                        val delArr = account.optJSONArray("deletedIds")
                        if (delArr != null) {
                            val keptDel = JSONArray()
                            for (dIdx in 0 until delArr.length()) {
                                val d = delArr.optString(dIdx)
                                if (d.isNotBlank() && d != existingId) keptDel.put(d)
                            }
                            account.put("deletedIds", keptDel)
                        }
                        consolidateDuplicateChatThreadsUnlocked(root, accountKey, account)
                        val updatedContactsArr = account.optJSONArray("contacts")
                        var survivingId = existingId
                        if (updatedContactsArr != null) {
                            for (cIdx in 0 until updatedContactsArr.length()) {
                                val cObj = updatedContactsArr.optJSONObject(cIdx) ?: continue
                                if (cObj.optString("threadType", "chat") != "chat") continue
                                val cNorm = NomiChatRepository.normalizeUsername(cObj.optString("username", ""))
                                val cPeer = cObj.optString("peerUid", "")
                                if ((cNorm.isNotBlank() && cNorm.equals(cleanHandle, ignoreCase = true)) ||
                                    (resolvedPeerUid.isNotBlank() && cPeer == resolvedPeerUid)
                                ) {
                                    survivingId = cObj.optString("id").ifBlank { existingId }
                                    break
                                }
                            }
                        }
                        root.put(accountKey, account)
                        writeRootUnlocked(
                            root = root,
                            notifyProfile = false,
                            notifyContacts = true,
                            notifyMessages = true,
                            notifyStories = false
                        )
                        return@withLock survivingId
                    }
                }

                val updatedContacts = JSONArray()
                updatedContacts.put(
                    JSONObject().apply {
                        put("id", contactId)
                        put("userId", accountKey)
                        put("name", finalName)
                        put("username", cleanHandle)
                        put("phone", cleanPhone)
                        put("threadType", validType)
                        put("bio", peerBio)
                        if (peerPhotoData != null) put("photoData", peerPhotoData) else put("photoData", JSONObject.NULL)
                        if (peerBannerData != null) put("bannerData", peerBannerData) else put("bannerData", JSONObject.NULL)
                        put("online", peerOnline)
                        put("typing", false)
                        put("unreadCount", 0L)
                        put("lastMessageText", "")
                        put("lastMessageFromMe", false)
                        put("lastMessageTimeLabel", "")
                        put("hasCallHistory", false)
                        put("lastCallDirection", "")
                        put("lastCallTimeLabel", "")
                        put("lastCallAtSec", 0L)
                        put("pinned", false)
                        put("locked", false)
                        put("blocked", false)
                        put("archived", false)
                        put("peerUid", resolvedPeerUid)
                        put("isRegisteredPeer", resolvedIsPeer)
                        put("accountStatus", peerAccountStatus)
                        put("reportCount", 0L)
                        put("reportedBy", JSONArray())
                        put("createdAtSec", nowSec)
                        put("updatedAtSec", nowSec)
                    }
                )
                for (i in 0 until existingContacts.length()) {
                    existingContacts.optJSONObject(i)?.let { updatedContacts.put(it) }
                }
                account.put("contacts", updatedContacts)

                val messagesObj = account.optJSONObject("messages") ?: JSONObject()
                if (!messagesObj.has(contactId)) {
                    messagesObj.put(contactId, JSONArray())
                }
                account.put("messages", messagesObj)

                root.put(accountKey, account)
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = true,
                    notifyMessages = true,
                    notifyStories = false
                )
                contactId
            }
        }
    }

    suspend fun setContactTyping(
        usernameKey: String,
        contactId: String,
        isTyping: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock
                val account = root.optJSONObject(accountKey) ?: return@withLock
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val contacts = account.optJSONArray("contacts") ?: return@withLock
                var modified = false
                for (i in 0 until contacts.length()) {
                    val obj = contacts.optJSONObject(i) ?: continue
                    if (obj.optString("id") == effectiveContactId) {
                        if (obj.optBoolean("typing", false) != isTyping) {
                            obj.put("typing", isTyping)
                            obj.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                            modified = true
                        }
                        break
                    }
                }
                if (modified) {
                    root.put(accountKey, account)
                    writeRootUnlocked(
                        root = root,
                        notifyProfile = false,
                        notifyContacts = true,
                        notifyMessages = false,
                        notifyStories = false
                    )
                }
            }
        }
    }

    suspend fun sendMessage(
        usernameKey: String,
        contactId: String,
        sender: String,
        text: String,
        aiGenerated: Boolean,
        incrementUnreadIfThem: Boolean = true,
        messageType: String = "text",
        mediaData: String? = null,
        durationSec: Long = 0L,
        replyToText: String? = null,
        replyToSender: String? = null,
        replyToMessageId: String? = null,
        isOneSeen: Boolean = false,
        isOpened: Boolean = false
    ): Result<Unit> = sendMessageWithDispatchSnapshot(
        usernameKey = usernameKey,
        contactId = contactId,
        sender = sender,
        text = text,
        aiGenerated = aiGenerated,
        incrementUnreadIfThem = incrementUnreadIfThem,
        messageType = messageType,
        mediaData = mediaData,
        durationSec = durationSec,
        replyToText = replyToText,
        replyToSender = replyToSender,
        replyToMessageId = replyToMessageId,
        isOneSeen = isOneSeen,
        isOpened = isOpened
    ).map { }

    suspend fun sendMessageWithDispatchSnapshot(
        usernameKey: String,
        contactId: String,
        sender: String,
        text: String,
        aiGenerated: Boolean,
        incrementUnreadIfThem: Boolean = true,
        messageType: String = "text",
        mediaData: String? = null,
        durationSec: Long = 0L,
        replyToText: String? = null,
        replyToSender: String? = null,
        replyToMessageId: String? = null,
        isOneSeen: Boolean = false,
        isOpened: Boolean = false
    ): Result<LocalMessageDispatchSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey)
                    ?: throw IllegalStateException("Account not found.")
                val account = root.optJSONObject(accountKey)
                    ?: throw IllegalStateException("Account not found.")
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val cleanType = when (messageType) {
                    "voice", "image", "file", "call" -> messageType
                    else -> "text"
                }
                val cleanMedia = mediaData?.takeIf { it.isNotBlank() && it.length <= 240_000 }
                val cleanDuration = durationSec.coerceIn(0L, 600L)
                val fallbackLabel = when (cleanType) {
                    "voice" -> "🎤 Voice message (${formatVoiceDuration(cleanDuration)})"
                    "image" -> "📷 Photo"
                    "file" -> "📎 Attachment"
                    "call" -> "📞 Voice call"
                    else -> ""
                }
                val cleanText = text.trim().ifBlank { fallbackLabel }.take(2000)
                require(cleanText.isNotEmpty()) { "Message cannot be empty." }
                val validSender = if (sender == "them") "them" else "me"
                val timeLabel = currentFormattedTime()
                val nowSec = System.currentTimeMillis() / 1000L

                var targetPeerHandle = ""
                var targetPeerUid = ""
                var targetThreadType = "chat"
                var disappearingSec = 0L
                var targetContactIdx = -1
                val contacts = account.optJSONArray("contacts") ?: JSONArray()
                for (i in 0 until contacts.length()) {
                    val obj = contacts.optJSONObject(i) ?: continue
                    if (obj.optString("id") == effectiveContactId) {
                        val currentUnread = obj.optLong("unreadCount", 0L)
                        val nextUnread = if (validSender == "them" && incrementUnreadIfThem) {
                            currentUnread + 1L
                        } else {
                            0L
                        }
                        disappearingSec = obj.optLong("disappearingSeconds", 0L).coerceAtLeast(0L)
                        obj.put("lastMessageText", cleanText.take(1000))
                        obj.put("lastMessageFromMe", validSender == "me")
                        obj.put("lastMessageTimeLabel", timeLabel)
                        obj.put("lastMessageReceiptStatus", MessageReceiptStatus.SENT.key)
                        obj.put("unreadCount", nextUnread)
                        obj.put("typing", false)
                        obj.put("updatedAtSec", nowSec)
                        if (cleanType == "call") {
                            obj.put("hasCallHistory", true)
                            obj.put("lastCallDirection", if (validSender == "me") "outgoing" else "incoming")
                            obj.put("lastCallTimeLabel", timeLabel)
                            obj.put("lastCallAtSec", nowSec)
                        }
                        targetPeerHandle = obj.optString("username", "")
                        targetPeerUid = obj.optString("peerUid", "")
                        targetThreadType = obj.optString("threadType", "chat")
                        targetContactIdx = i
                        break
                    }
                }
                val expiresAtMs = if (disappearingSec > 0L) {
                    System.currentTimeMillis() + disappearingSec * 1000L
                } else {
                    0L
                }

                val sentMsgId = "m_${UUID.randomUUID().toString().take(8)}"
                val senderMsgJson = JSONObject().apply {
                    put("id", sentMsgId)
                    put("userId", usernameKey)
                    put("contactId", effectiveContactId)
                    put("sender", validSender)
                    put("text", cleanText)
                    put("messageType", cleanType)
                    if (cleanMedia != null) put("mediaData", cleanMedia) else put("mediaData", JSONObject.NULL)
                    put("durationSec", cleanDuration)
                    put("expiresAtMs", expiresAtMs)
                    put("timeLabel", timeLabel)
                    put("aiGenerated", aiGenerated)
                    put("receiptStatus", MessageReceiptStatus.SENT.key)
                    put("isOneSeen", isOneSeen)
                    put("oneSeen", isOneSeen)
                    put("isOpened", isOpened)
                    put("opened", isOpened)
                    put("createdAtSec", nowSec)
                    if (!replyToText.isNullOrBlank()) put("replyToText", replyToText) else put("replyToText", JSONObject.NULL)
                    if (!replyToSender.isNullOrBlank()) put("replyToSender", replyToSender) else put("replyToSender", JSONObject.NULL)
                    if (!replyToMessageId.isNullOrBlank()) put("replyToMessageId", replyToMessageId) else put("replyToMessageId", JSONObject.NULL)
                }
                if (targetContactIdx >= 0) {
                    contacts.optJSONObject(targetContactIdx)?.put("lastMessageId", sentMsgId)
                }

                val messagesObj = account.optJSONObject("messages") ?: JSONObject()
                val msgArr = messagesObj.optJSONArray(effectiveContactId) ?: JSONArray()
                msgArr.put(senderMsgJson)
                messagesObj.put(effectiveContactId, msgArr)
                account.put("messages", messagesObj)
                account.put("contacts", contacts)
                root.put(accountKey, account)

                // Cross-account local delivery if target handle is another registered local account
                if (validSender == "me" && targetThreadType == "chat" && (targetPeerHandle.isNotBlank() || targetPeerUid.isNotBlank())) {
                    val peerKey = findAccountKeyByUsernameUnlocked(root, targetPeerHandle)
                        ?: findAccountKeyByUsernameUnlocked(root, targetPeerUid)
                    if (peerKey != null && peerKey != accountKey) {
                        val peerAccount = root.optJSONObject(peerKey)
                        if (peerAccount != null && peerAccount.optString("accountStatus", "active") != "banned") {
                            val peerUsernameHandle = peerAccount.optString("username", peerKey)
                            val visibleToPeer = canAccountShowProfileTo(account, peerKey, peerUsernameHandle)
                            val senderBio = if (visibleToPeer) account.optString("bio", "").take(200) else ""
                            val senderPhoto = if (visibleToPeer && !account.isNull("photoData")) {
                                account.optString("photoData").takeIf { it.isNotBlank() }
                            } else null
                            val senderBanner = if (visibleToPeer && !account.isNull("bannerData")) {
                                account.optString("bannerData").takeIf { it.isNotBlank() }
                            } else null
                            val deliveredPeerContactId = deliverToLocalPeerUnlocked(
                                root = root,
                                peerKey = peerKey,
                                peerAccount = peerAccount,
                                senderHandle = account.optString("username", usernameKey),
                                senderDisplayName = account.optString("displayName", usernameKey),
                                senderBio = senderBio,
                                senderPhotoData = senderPhoto,
                                senderBannerData = senderBanner,
                                visibleToPeer = visibleToPeer,
                                senderKey = accountKey,
                                text = cleanText,
                                messageType = cleanType,
                                mediaData = cleanMedia,
                                durationSec = cleanDuration,
                                timeLabel = timeLabel,
                                nowSec = nowSec,
                                replyToText = replyToText,
                                replyToSender = replyToSender,
                                replyToMessageId = replyToMessageId,
                                senderMessageId = sentMsgId,
                                senderContactId = effectiveContactId,
                                isOneSeen = isOneSeen,
                                isOpened = isOpened
                            )
                            if (deliveredPeerContactId != null) {
                                senderMsgJson.put("receiptStatus", MessageReceiptStatus.DELIVERED.key)
                                if (targetContactIdx >= 0) {
                                    contacts.optJSONObject(targetContactIdx)
                                        ?.put("lastMessageReceiptStatus", MessageReceiptStatus.DELIVERED.key)
                                }
                            }
                            root.put(peerKey, peerAccount)
                        }
                    }
                }

                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = true,
                    notifyMessages = true,
                    notifyStories = false
                )
                LocalMessageDispatchSnapshot(
                    peerUid = targetPeerUid,
                    peerUsername = targetPeerHandle,
                    sentMessage = jsonToChatMessage(senderMsgJson),
                    senderProfile = jsonToUserProfile(account)
                )
            }
        }
    }

    private fun deliverToLocalPeerUnlocked(
        root: JSONObject,
        peerKey: String,
        peerAccount: JSONObject,
        senderHandle: String,
        senderDisplayName: String,
        senderBio: String,
        senderPhotoData: String?,
        senderBannerData: String?,
        visibleToPeer: Boolean,
        senderKey: String,
        text: String,
        messageType: String,
        mediaData: String?,
        durationSec: Long,
        timeLabel: String,
        nowSec: Long,
        replyToText: String? = null,
        replyToSender: String? = null,
        replyToMessageId: String? = null,
        senderMessageId: String? = null,
        senderContactId: String? = null,
        markReadIfContactId: String? = null,
        isOneSeen: Boolean = false,
        isOpened: Boolean = false
    ): String? {
        if (!senderMessageId.isNullOrBlank() && readDeletedMessageIdsSetUnlocked(peerAccount).contains(senderMessageId)) {
            return null
        }

        consolidateDuplicateChatThreadsUnlocked(root, peerKey, peerAccount)
        val peerContacts = peerAccount.optJSONArray("contacts") ?: JSONArray()
        var peerContactObj: JSONObject? = null
        var peerContactId = ""

        val resolvedSenderKey = findAccountKeyByUsernameUnlocked(root, senderHandle)
            ?: findAccountKeyByUsernameUnlocked(root, senderKey)
        val resolvedSenderAcc = resolvedSenderKey?.let { root.optJSONObject(it) }
        val normSenderHandle = NomiChatRepository.normalizeUsername(
            resolvedSenderAcc?.optString("username", "").orEmpty().ifBlank { senderHandle }
        )
        val normSenderKey = NomiChatRepository.normalizeUsername(senderKey)
        val resolvedSenderUid = resolvedSenderAcc?.optString("userId", "").orEmpty()

        val senderAliases = buildSet {
            if (normSenderHandle.isNotBlank()) add(normSenderHandle.lowercase())
            if (normSenderKey.isNotBlank()) add(normSenderKey.lowercase())
            if (senderHandle.isNotBlank()) add(senderHandle.trim().removePrefix("@").lowercase())
            if (senderKey.isNotBlank()) add(senderKey.trim().lowercase())
            if (!resolvedSenderKey.isNullOrBlank()) add(resolvedSenderKey.trim().lowercase())
            if (resolvedSenderUid.isNotBlank()) add(resolvedSenderUid.trim().lowercase())
        }

        for (i in 0 until peerContacts.length()) {
            val obj = peerContacts.optJSONObject(i) ?: continue
            if (obj.optString("threadType", "chat") != "chat") continue
            val cUser = obj.optString("username", "")
            val cNorm = NomiChatRepository.normalizeUsername(cUser)
            val cPeerUid = obj.optString("peerUid", "")
            val cPeerNorm = NomiChatRepository.normalizeUsername(cPeerUid)
            val contactIdentifiers = listOf(
                cNorm.lowercase(),
                cUser.trim().removePrefix("@").lowercase(),
                cPeerUid.trim().lowercase(),
                cPeerNorm.lowercase()
            ).filter { it.isNotBlank() }

            if (contactIdentifiers.any { it in senderAliases }) {
                peerContactObj = obj
                peerContactId = obj.optString("id")
                break
            }
        }

        if (peerContactObj?.optBoolean("blocked", false) == true) {
            return null
        }

        val peerMessagesObj = peerAccount.optJSONObject("messages") ?: JSONObject()
        if (!senderMessageId.isNullOrBlank() && peerContactId.isNotBlank()) {
            val existingArr = peerMessagesObj.optJSONArray(peerContactId)
            if (existingArr != null) {
                for (i in 0 until existingArr.length()) {
                    val existingMsg = existingArr.optJSONObject(i) ?: continue
                    if (existingMsg.optString("senderMessageId") == senderMessageId ||
                        existingMsg.optString("id") == senderMessageId
                    ) {
                        return peerContactId
                    }
                }
            }
        }

        val isMuted = peerContactObj?.optBoolean("muted", false) == true
        val peerDisappearingSec = (peerContactObj?.optLong("disappearingSeconds", 0L) ?: 0L).coerceAtLeast(0L)
        val expiresAtMs = if (peerDisappearingSec > 0L) {
            System.currentTimeMillis() + peerDisappearingSec * 1000L
        } else {
            0L
        }

        val canonicalUsername = normSenderHandle.ifBlank { senderHandle.trim().removePrefix("@") }
        val canonicalPeerUid = resolvedSenderKey ?: senderKey.ifBlank { canonicalUsername }
        val isCallMsg = messageType == "call"
        val incomingMsgId = "m_${UUID.randomUUID().toString().take(8)}"

        if (peerContactObj == null) {
            peerContactId = "c_${UUID.randomUUID().toString().take(8)}"
        }
        val isActiveOpen = !markReadIfContactId.isNullOrBlank() &&
            (markReadIfContactId == peerContactId ||
                resolveContactIdUnlocked(peerAccount, markReadIfContactId) == peerContactId)
        val initialReceiptStatus = if (isActiveOpen) {
            MessageReceiptStatus.READ.key
        } else {
            MessageReceiptStatus.DELIVERED.key
        }

        if (peerContactObj == null) {
            val newContact = JSONObject().apply {
                put("id", peerContactId)
                put("userId", peerKey)
                put("name", senderDisplayName)
                put("username", canonicalUsername)
                put("phone", "@$canonicalUsername")
                put("threadType", "chat")
                put("bio", senderBio)
                if (senderPhotoData != null) put("photoData", senderPhotoData) else put("photoData", JSONObject.NULL)
                if (senderBannerData != null) put("bannerData", senderBannerData) else put("bannerData", JSONObject.NULL)
                put("online", false)
                put("typing", false)
                put("unreadCount", if (isActiveOpen) 0L else 1L)
                put("lastMessageText", text.take(1000))
                put("lastMessageFromMe", false)
                put("lastMessageTimeLabel", timeLabel)
                put("lastMessageReceiptStatus", initialReceiptStatus)
                put("lastMessageId", incomingMsgId)
                put("hasCallHistory", isCallMsg)
                put("lastCallDirection", if (isCallMsg) "incoming" else "")
                put("lastCallTimeLabel", if (isCallMsg) timeLabel else "")
                put("lastCallAtSec", if (isCallMsg) nowSec else 0L)
                put("pinned", false)
                put("locked", false)
                put("blocked", false)
                put("archived", false)
                put("muted", false)
                put("disappearingSeconds", 0L)
                put("chatTheme", "classic")
                put("peerUid", canonicalPeerUid)
                put("isRegisteredPeer", true)
                put("accountStatus", "active")
                put("reportCount", 0L)
                put("reportedBy", JSONArray())
                put("createdAtSec", nowSec)
                put("updatedAtSec", nowSec)
            }
            val updatedContacts = JSONArray()
            updatedContacts.put(newContact)
            for (i in 0 until peerContacts.length()) {
                peerContacts.optJSONObject(i)?.let { updatedContacts.put(it) }
            }
            peerAccount.put("contacts", updatedContacts)
        } else {
            val prevUnread = peerContactObj.optLong("unreadCount", 0L)
            if (!peerContactObj.optBoolean("customRenamed", false)) {
                peerContactObj.put("name", senderDisplayName)
            }
            if (canonicalUsername.isNotBlank()) {
                peerContactObj.put("username", canonicalUsername)
            }
            if (canonicalPeerUid.isNotBlank() && peerContactObj.optString("peerUid", "").isBlank()) {
                peerContactObj.put("peerUid", canonicalPeerUid)
            }
            peerContactObj.put("bio", senderBio)
            if (!visibleToPeer) {
                peerContactObj.put("photoData", JSONObject.NULL)
                peerContactObj.put("bannerData", JSONObject.NULL)
            } else {
                if (senderPhotoData != null) {
                    peerContactObj.put("photoData", senderPhotoData)
                }
                if (senderBannerData != null) {
                    peerContactObj.put("bannerData", senderBannerData)
                }
            }
            peerContactObj.put("lastMessageText", text.take(1000))
            peerContactObj.put("lastMessageFromMe", false)
            peerContactObj.put("lastMessageTimeLabel", timeLabel)
            peerContactObj.put("lastMessageReceiptStatus", initialReceiptStatus)
            peerContactObj.put("lastMessageId", incomingMsgId)
            if (isCallMsg) {
                peerContactObj.put("hasCallHistory", true)
                peerContactObj.put("lastCallDirection", "incoming")
                peerContactObj.put("lastCallTimeLabel", timeLabel)
                peerContactObj.put("lastCallAtSec", nowSec)
            }
            peerContactObj.put("unreadCount", if (isActiveOpen) 0L else prevUnread + 1L)
            peerContactObj.put("typing", false)
            peerContactObj.put("updatedAtSec", nowSec)
            peerAccount.put("contacts", peerContacts)
        }

        val peerDeleted = peerAccount.optJSONArray("deletedIds")
        if (peerDeleted != null) {
            val keptDeleted = JSONArray()
            for (i in 0 until peerDeleted.length()) {
                val id = peerDeleted.optString(i)
                if (id != peerContactId) keptDeleted.put(id)
            }
            peerAccount.put("deletedIds", keptDeleted)
        }

        val peerMsgArr = peerMessagesObj.optJSONArray(peerContactId) ?: JSONArray()
        peerMsgArr.put(
            JSONObject().apply {
                put("id", incomingMsgId)
                put("userId", peerKey)
                put("contactId", peerContactId)
                put("sender", "them")
                put("text", text)
                put("messageType", messageType)
                if (mediaData != null) put("mediaData", mediaData) else put("mediaData", JSONObject.NULL)
                put("durationSec", durationSec)
                put("expiresAtMs", expiresAtMs)
                put("timeLabel", timeLabel)
                put("aiGenerated", false)
                put("receiptStatus", initialReceiptStatus)
                put("isOneSeen", isOneSeen)
                put("oneSeen", isOneSeen)
                put("isOpened", isOpened)
                put("opened", isOpened)
                if (!senderMessageId.isNullOrBlank()) put("senderMessageId", senderMessageId)
                if (!senderContactId.isNullOrBlank()) put("senderContactId", senderContactId)
                put("senderPeerKey", senderKey)
                put("createdAtSec", nowSec)
                if (!replyToText.isNullOrBlank()) put("replyToText", replyToText) else put("replyToText", JSONObject.NULL)
                if (!replyToSender.isNullOrBlank()) put("replyToSender", replyToSender) else put("replyToSender", JSONObject.NULL)
                if (!replyToMessageId.isNullOrBlank()) put("replyToMessageId", replyToMessageId) else put("replyToMessageId", JSONObject.NULL)
            }
        )
        peerMessagesObj.put(peerContactId, peerMsgArr)
        peerAccount.put("messages", peerMessagesObj)
        if (!isMuted && !isActiveOpen) {
            _incomingAlerts.tryEmit(
                IncomingMessageAlert(
                    contactId = peerContactId,
                    senderName = senderDisplayName,
                    senderHandle = senderHandle,
                    text = text,
                    recipientUserId = peerKey
                )
            )
        }
        return peerContactId
    }

    suspend fun markThreadRead(usernameKey: String, contactId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock
                val account = root.optJSONObject(accountKey) ?: return@withLock
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val contacts = account.optJSONArray("contacts") ?: return@withLock
                var anyChanged = false
                for (i in 0 until contacts.length()) {
                    val obj = contacts.optJSONObject(i) ?: continue
                    if (obj.optString("id") == effectiveContactId) {
                        if (obj.optLong("unreadCount", 0L) != 0L) {
                            obj.put("unreadCount", 0L)
                            anyChanged = true
                        }
                        break
                    }
                }
                val messagesObj = account.optJSONObject("messages")
                val msgArr = messagesObj?.optJSONArray(effectiveContactId)
                if (msgArr != null) {
                    for (i in 0 until msgArr.length()) {
                        val mObj = msgArr.optJSONObject(i) ?: continue
                        if (mObj.optString("sender") == "them" &&
                            mObj.optString("receiptStatus", "delivered") != MessageReceiptStatus.READ.key
                        ) {
                            mObj.put("receiptStatus", MessageReceiptStatus.READ.key)
                            anyChanged = true
                            val sKey = mObj.optString("senderPeerKey", "")
                            val sContactId = mObj.optString("senderContactId", "")
                            val sMsgId = mObj.optString("senderMessageId", "")
                            if (sKey.isNotBlank() && sContactId.isNotBlank() && sMsgId.isNotBlank()) {
                                val senderAccKey = findAccountKeyByUsernameUnlocked(root, sKey)
                                val senderAcc = senderAccKey?.let { root.optJSONObject(it) }
                                if (senderAcc != null) {
                                    val resolvedSenderCid = resolveContactIdUnlocked(senderAcc, sContactId)
                                    val senderMsgs = senderAcc.optJSONObject("messages")?.optJSONArray(resolvedSenderCid)
                                    if (senderMsgs != null) {
                                        for (j in 0 until senderMsgs.length()) {
                                            val sm = senderMsgs.optJSONObject(j) ?: continue
                                            if (sm.optString("id") == sMsgId) {
                                                sm.put("receiptStatus", MessageReceiptStatus.READ.key)
                                                break
                                            }
                                        }
                                    }
                                    val senderContacts = senderAcc.optJSONArray("contacts")
                                    if (senderContacts != null) {
                                        for (j in 0 until senderContacts.length()) {
                                            val sc = senderContacts.optJSONObject(j) ?: continue
                                            if (sc.optString("id") == resolvedSenderCid &&
                                                sc.optString("lastMessageId", "") == sMsgId
                                            ) {
                                                sc.put("lastMessageReceiptStatus", MessageReceiptStatus.READ.key)
                                                break
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (anyChanged) {
                    root.put(accountKey, account)
                    writeRootUnlocked(
                        root = root,
                        notifyProfile = false,
                        notifyContacts = true,
                        notifyMessages = true,
                        notifyStories = false
                    )
                }
            }
        }
    }

    suspend fun toggleLockChat(
        usernameKey: String,
        contactId: String,
        locked: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock
                val account = root.optJSONObject(accountKey) ?: return@withLock
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val contacts = account.optJSONArray("contacts") ?: return@withLock
                for (i in 0 until contacts.length()) {
                    val obj = contacts.optJSONObject(i) ?: continue
                    if (obj.optString("id") == effectiveContactId) {
                        obj.put("locked", locked)
                        obj.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                        break
                    }
                }
                root.put(accountKey, account)
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = true,
                    notifyMessages = false,
                    notifyStories = false
                )
            }
        }
    }

    suspend fun toggleBlockChat(
        usernameKey: String,
        contactId: String,
        blocked: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock
                val account = root.optJSONObject(accountKey) ?: return@withLock
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val contacts = account.optJSONArray("contacts") ?: return@withLock
                for (i in 0 until contacts.length()) {
                    val obj = contacts.optJSONObject(i) ?: continue
                    if (obj.optString("id") == effectiveContactId) {
                        obj.put("blocked", blocked)
                        obj.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                        break
                    }
                }
                root.put(accountKey, account)
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = true,
                    notifyMessages = false,
                    notifyStories = false
                )
            }
        }
    }

    suspend fun toggleArchiveChat(
        usernameKey: String,
        contactId: String,
        archived: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock
                val account = root.optJSONObject(accountKey) ?: return@withLock
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val contacts = account.optJSONArray("contacts") ?: return@withLock
                for (i in 0 until contacts.length()) {
                    val obj = contacts.optJSONObject(i) ?: continue
                    if (obj.optString("id") == effectiveContactId) {
                        obj.put("archived", archived)
                        obj.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                        break
                    }
                }
                root.put(accountKey, account)
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = true,
                    notifyMessages = false,
                    notifyStories = false
                )
            }
        }
    }

    suspend fun toggleMuteChat(
        usernameKey: String,
        contactId: String,
        muted: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock
                val account = root.optJSONObject(accountKey) ?: return@withLock
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val contacts = account.optJSONArray("contacts") ?: return@withLock
                for (i in 0 until contacts.length()) {
                    val obj = contacts.optJSONObject(i) ?: continue
                    if (obj.optString("id") == effectiveContactId) {
                        obj.put("muted", muted)
                        obj.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                        break
                    }
                }
                root.put(accountKey, account)
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = true,
                    notifyMessages = false,
                    notifyStories = false
                )
            }
        }
    }

    suspend fun setDisappearingMessages(
        usernameKey: String,
        contactId: String,
        seconds: Long
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock
                val account = root.optJSONObject(accountKey) ?: return@withLock
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val contacts = account.optJSONArray("contacts") ?: return@withLock
                for (i in 0 until contacts.length()) {
                    val obj = contacts.optJSONObject(i) ?: continue
                    if (obj.optString("id") == effectiveContactId) {
                        obj.put("disappearingSeconds", seconds.coerceIn(0L, 7_776_000L))
                        obj.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                        break
                    }
                }
                root.put(accountKey, account)
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = true,
                    notifyMessages = false,
                    notifyStories = false
                )
            }
        }
    }

    suspend fun setChatTheme(
        usernameKey: String,
        contactId: String,
        themeKey: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val validKey = com.example.data.model.ChatThemeStyle.fromKey(themeKey).key
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock
                val account = root.optJSONObject(accountKey) ?: return@withLock
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val contacts = account.optJSONArray("contacts") ?: return@withLock
                for (i in 0 until contacts.length()) {
                    val obj = contacts.optJSONObject(i) ?: continue
                    if (obj.optString("id") == effectiveContactId) {
                        obj.put("chatTheme", validKey)
                        obj.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                        break
                    }
                }
                root.put(accountKey, account)
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = true,
                    notifyMessages = false,
                    notifyStories = false
                )
            }
        }
    }

    suspend fun clearChatMessages(
        usernameKey: String,
        contactId: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock
                val account = root.optJSONObject(accountKey) ?: return@withLock
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val contacts = account.optJSONArray("contacts") ?: return@withLock
                for (i in 0 until contacts.length()) {
                    val obj = contacts.optJSONObject(i) ?: continue
                    if (obj.optString("id") == effectiveContactId) {
                        obj.put("lastMessageText", "")
                        obj.put("lastMessageFromMe", false)
                        obj.put("lastMessageTimeLabel", "")
                        obj.put("lastMessageReceiptStatus", MessageReceiptStatus.SENT.key)
                        obj.put("lastMessageId", "")
                        obj.put("hasCallHistory", false)
                        obj.put("lastCallDirection", "")
                        obj.put("lastCallTimeLabel", "")
                        obj.put("lastCallAtSec", 0L)
                        obj.put("unreadCount", 0L)
                        obj.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                        break
                    }
                }
                val messagesObj = account.optJSONObject("messages") ?: JSONObject()
                val clearedIds = mutableListOf<String>()
                for (keyToClear in listOf(effectiveContactId, contactId).distinct()) {
                    val arr = messagesObj.optJSONArray(keyToClear) ?: continue
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        m.optCleanString("id").takeIf { it.isNotBlank() }?.let { clearedIds.add(it) }
                        m.optCleanString("senderMessageId").takeIf { it.isNotBlank() }?.let { clearedIds.add(it) }
                    }
                }
                recordDeletedMessageIdsUnlocked(account, clearedIds)
                messagesObj.put(effectiveContactId, JSONArray())
                if (effectiveContactId != contactId) {
                    messagesObj.remove(contactId)
                }
                account.put("messages", messagesObj)
                root.put(accountKey, account)
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = true,
                    notifyMessages = true,
                    notifyStories = false
                )
            }
        }
    }

    suspend fun renameChat(
        usernameKey: String,
        contactId: String,
        newName: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanName = newName.trim().take(60)
            require(cleanName.isNotEmpty()) { "Chat name cannot be empty." }
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock
                val account = root.optJSONObject(accountKey) ?: return@withLock
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val contacts = account.optJSONArray("contacts") ?: return@withLock
                for (i in 0 until contacts.length()) {
                    val obj = contacts.optJSONObject(i) ?: continue
                    if (obj.optString("id") == effectiveContactId) {
                        obj.put("name", cleanName)
                        obj.put("customRenamed", true)
                        obj.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                        break
                    }
                }
                root.put(accountKey, account)
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = true,
                    notifyMessages = false,
                    notifyStories = false
                )
            }
        }
    }

    suspend fun deleteChatPermanently(
        usernameKey: String,
        contactId: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock
                val account = root.optJSONObject(accountKey) ?: return@withLock
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val contacts = account.optJSONArray("contacts") ?: JSONArray()
                val filteredContacts = JSONArray()
                for (i in 0 until contacts.length()) {
                    val obj = contacts.optJSONObject(i) ?: continue
                    val cid = obj.optString("id")
                    if (cid != effectiveContactId && cid != contactId) {
                        filteredContacts.put(obj)
                    }
                }
                account.put("contacts", filteredContacts)

                val messagesObj = account.optJSONObject("messages")
                if (messagesObj != null) {
                    val deletedMsgIds = mutableListOf<String>()
                    for (keyToRemove in listOf(effectiveContactId, contactId).distinct()) {
                        val arr = messagesObj.optJSONArray(keyToRemove)
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val m = arr.optJSONObject(i) ?: continue
                                m.optCleanString("id").takeIf { it.isNotBlank() }?.let { deletedMsgIds.add(it) }
                                m.optCleanString("senderMessageId").takeIf { it.isNotBlank() }?.let { deletedMsgIds.add(it) }
                            }
                        }
                        messagesObj.remove(keyToRemove)
                    }
                    recordDeletedMessageIdsUnlocked(account, deletedMsgIds)
                }

                val deletedArr = account.optJSONArray("deletedIds") ?: JSONArray()
                val deletedExisting = HashSet<String>(deletedArr.length())
                for (i in 0 until deletedArr.length()) {
                    deletedArr.optString(i).takeIf { it.isNotBlank() }?.let { deletedExisting.add(it) }
                }
                for (idToRecord in listOf(effectiveContactId, contactId).distinct()) {
                    if (idToRecord.isNotBlank() && !deletedExisting.contains(idToRecord)) {
                        deletedArr.put(idToRecord)
                        deletedExisting.add(idToRecord)
                    }
                }
                account.put("deletedIds", deletedArr)

                root.put(accountKey, account)
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = true,
                    notifyMessages = true,
                    notifyStories = false
                )
            }
        }
    }

    suspend fun reportUserAccount(
        usernameKey: String,
        contact: ChatThread,
        reporterUsername: String,
        reason: String = "Other"
    ): Result<ReportOutcome> = withContext(Dispatchers.IO) {
        runCatching {
            val outcome = mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey)
                    ?: throw IllegalStateException("Account not found.")
                val account = root.optJSONObject(accountKey)
                    ?: throw IllegalStateException("Account not found.")
                val contacts = account.optJSONArray("contacts") ?: JSONArray()
                val reporterKey = NomiChatRepository.normalizeUsername(reporterUsername.ifBlank { usernameKey })

                var targetObj: JSONObject? = null
                for (i in 0 until contacts.length()) {
                    val obj = contacts.optJSONObject(i) ?: continue
                    if (obj.optString("id") == contact.id) {
                        targetObj = obj
                        break
                    }
                }
                if (targetObj == null) {
                    return@withLock ReportOutcome(
                        ok = false,
                        message = "Contact not found.",
                        status = contact.accountStatus,
                        count = contact.reportCount
                    )
                }

                val reportedArr = targetObj.optJSONArray("reportedBy") ?: JSONArray()
                val reporters = mutableListOf<String>()
                for (i in 0 until reportedArr.length()) {
                    reporters.add(reportedArr.optString(i))
                }

                if (reporters.contains(reporterKey)) {
                    return@withLock ReportOutcome(
                        ok = false,
                        message = "You have already reported this account.",
                        status = targetObj.optString("accountStatus", "active"),
                        count = targetObj.optLong("reportCount", reporters.size.toLong())
                    )
                }

                reporters.add(reporterKey)
                val updatedCount = reporters.size.toLong()
                val updatedStatus = if (updatedCount >= BAN_REPORT_LIMIT) "banned" else "active"

                targetObj.put("reportedBy", JSONArray(reporters))
                targetObj.put("reportCount", updatedCount)
                targetObj.put("accountStatus", updatedStatus)
                targetObj.put("updatedAtSec", System.currentTimeMillis() / 1000L)

                if (updatedStatus == "banned") {
                    targetObj.put("bannedByAdmin", true)
                    val peerKey = findAccountKeyByUsernameUnlocked(root, contact.peerUid.ifBlank { contact.username })
                    if (peerKey != null) {
                        root.optJSONObject(peerKey)?.apply {
                            put("accountStatus", "banned")
                            put("bannedByAdmin", true)
                            put("reportCount", updatedCount)
                            put("updatedAtSec", System.currentTimeMillis() / 1000L)
                            root.put(peerKey, this)
                        }
                    } else {
                        // Also suspend any account record matching contact username
                        val cleanPeerHandle = NomiChatRepository.normalizeUsername(contact.username)
                        if (cleanPeerHandle.isNotBlank()) {
                            val accKey = findAccountKeyByUsernameUnlocked(root, cleanPeerHandle)
                            if (accKey != null) {
                                root.optJSONObject(accKey)?.apply {
                                    put("accountStatus", "banned")
                                    put("bannedByAdmin", true)
                                    put("reportCount", updatedCount)
                                    put("updatedAtSec", System.currentTimeMillis() / 1000L)
                                    root.put(accKey, this)
                                }
                            }
                        }
                    }
                }

                root.put(accountKey, account)
                writeRootUnlocked(root)

                val feedback = if (updatedStatus == "banned") {
                    "Thanks for reporting ${contact.name}. This account has been permanently banned due to community reports."
                } else {
                    "Thank you for reporting ${contact.name}. Our moderation team will review this account."
                }
                ReportOutcome(ok = true, message = feedback, status = updatedStatus, count = updatedCount)
            }
            if (outcome.ok) {
                val isPermBanned = outcome.status == "banned" || outcome.count >= BAN_REPORT_LIMIT
                appendModerationAlert(
                    alertType = if (isPermBanned) "auto_permanent_ban" else "report",
                    reportedUid = contact.peerUid.ifBlank { contact.username },
                    reportedUsername = contact.username.ifBlank { contact.name },
                    reportedDisplayName = contact.name,
                    reporterUid = usernameKey,
                    reporterUsername = reporterUsername.ifBlank { usernameKey },
                    reason = if (isPermBanned) "Reached ${outcome.count} reports (Auto Permanent Ban). Sent alert to admin $ADMIN_GMAIL." else (reason.ifBlank { "Other" }),
                    aiRecommendation = if (isPermBanned) "BANNED" else "REVIEW",
                    aiRiskLevel = if (isPermBanned) "HIGH" else "MEDIUM",
                    aiAnalysis = if (isPermBanned) "Account automatically permanently banned after ${outcome.count} user reports. Notification dispatched to admin $ADMIN_GMAIL." else "New report submitted."
                )
            }
            outcome
        }
    }

    suspend fun submitBanAppeal(
        usernameKey: String,
        appealMessage: String,
        aiRecommendation: String,
        aiRiskLevel: String,
        aiAnalysis: String,
        aiPrompt: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanHandle = NomiChatRepository.normalizeUsername(usernameKey).take(40)
            require(cleanHandle.isNotBlank()) { "Username cannot be blank." }
            val cleanAppeal = appealMessage.trim().take(500)
            require(cleanAppeal.isNotBlank()) { "Appeal message cannot be blank." }
            var resolvedUid = cleanHandle
            var resolvedHandle = cleanHandle
            var resolvedDisplayName = cleanHandle
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, cleanHandle) ?: cleanHandle
                val account = root.optJSONObject(accountKey)
                if (account != null) {
                    resolvedUid = account.optString("userId", accountKey)
                    resolvedHandle = account.optString("username", cleanHandle).ifBlank { cleanHandle }
                    resolvedDisplayName = account.optString("displayName", resolvedHandle).ifBlank { resolvedHandle }
                    val appeals = account.optJSONArray("appeals") ?: JSONArray()
                    appeals.put(
                        JSONObject().apply {
                            put("id", UUID.randomUUID().toString())
                            put("appealMessage", cleanAppeal)
                            put("aiRecommendation", aiRecommendation)
                            put("aiRiskLevel", aiRiskLevel)
                            put("aiAnalysis", aiAnalysis.take(350))
                            put("aiPrompt", aiPrompt.take(250))
                            put("status", "pending")
                            put("createdAtMs", System.currentTimeMillis())
                        }
                    )
                    account.put("appeals", appeals)
                    root.put(accountKey, account)
                    writeRootUnlocked(root)
                }
            }
            appendModerationAlert(
                alertType = "appeal",
                reportedUid = resolvedUid,
                reportedUsername = resolvedHandle,
                reportedDisplayName = resolvedDisplayName,
                reporterUid = resolvedUid,
                reporterUsername = resolvedHandle,
                reason = "Ban Appeal",
                appealMessage = cleanAppeal,
                aiRecommendation = aiRecommendation.trim().uppercase().takeIf { it == "RESTORE" || it == "KEEP_BANNED" } ?: "KEEP_BANNED",
                aiRiskLevel = aiRiskLevel.trim().uppercase().takeIf { it == "LOW" || it == "MEDIUM" || it == "HIGH" } ?: "MEDIUM",
                aiAnalysis = aiAnalysis,
                aiPrompt = aiPrompt
            )
            Unit
        }
    }

    private fun canAccountShowProfileTo(
        ownerAccount: JSONObject,
        viewerKey: String,
        viewerUsername: String = ""
    ): Boolean {
        val ownerUid = ownerAccount.optString("userId", ownerAccount.optString("username", ""))
        val visibility = ownerAccount.optString("profileVisibility", ProfileVisibilityMode.EVERYONE.key)
        val allowedArr = ownerAccount.optJSONArray("allowedViewerUids") ?: JSONArray()
        val allowedList = List(allowedArr.length()) { idx -> allowedArr.optString(idx) }
            .filter { it.isNotBlank() }
        val maxViewers = ownerAccount.optLong("maxProfileViewers", 0L)
        return NomiChatRepository.canViewerSeeProfile(
            profileVisibility = visibility,
            allowedViewerUids = allowedList,
            maxProfileViewers = maxViewers,
            ownerUid = ownerUid,
            viewerUid = viewerKey,
            viewerUsername = viewerUsername
        )
    }

    private fun jsonToUserProfile(obj: JSONObject): UserProfile {
        val createdSec = obj.optLong("createdAtSec", 0L)
        val updatedSec = obj.optLong("updatedAtSec", 0L)
        val rawPhoto = if (obj.isNull("photoData")) null else obj.optString("photoData").takeIf { it.isNotBlank() }
        val rawBanner = if (obj.isNull("bannerData")) null else obj.optString("bannerData").takeIf { it.isNotBlank() }
        val allowedArr = obj.optJSONArray("allowedViewerUids") ?: JSONArray()
        val allowedList = List(allowedArr.length()) { idx -> allowedArr.optString(idx) }
            .filter { it.isNotBlank() }
        val settingsObj = obj.optJSONObject("settings")
        val themeModeStr = settingsObj?.optString("themeMode", "").orEmpty()
        val notifPref = if (settingsObj != null && settingsObj.has("notificationsEnabled")) {
            settingsObj.optBoolean("notificationsEnabled")
        } else null
        val smartAiPref = if (settingsObj != null && settingsObj.has("smartAiEnabled")) {
            settingsObj.optBoolean("smartAiEnabled")
        } else null
        val pinHashStr = settingsObj?.optString("appLockPinHash", "").orEmpty()
        return UserProfile(
            id = obj.optString("userId", ""),
            userId = obj.optString("userId", ""),
            displayName = obj.optString("displayName", ""),
            username = obj.optString("username", ""),
            email = obj.optString("email", ""),
            bio = obj.optString("bio", "Dream Big... 💚"),
            dob = obj.optString("dob", "2000-01-01"),
            provider = obj.optString("provider", "username"),
            photoData = rawPhoto,
            bannerData = rawBanner,
            profileVisibility = ProfileVisibilityMode.fromKey(
                obj.optString("profileVisibility", ProfileVisibilityMode.EVERYONE.key)
            ).key,
            allowedViewerUids = allowedList,
            maxProfileViewers = obj.optLong("maxProfileViewers", 0L).coerceIn(0L, 500L),
            online = obj.optBoolean("online", false),
            showOnlineStatus = obj.optBoolean("showOnlineStatus", true),
            verified = obj.optBoolean("verified", false),
            premiumUnlocked = true,
            accountStatus = obj.optString("accountStatus", "active"),
            bannedByAdmin = obj.optBoolean("bannedByAdmin", false),
            reportCount = obj.optLong("reportCount", 0L),
            themeMode = themeModeStr,
            notificationsEnabled = notifPref,
            smartAiEnabled = smartAiPref,
            appLockPinHash = pinHashStr,
            createdAt = CloudTimestamp(createdSec, 0),
            updatedAt = CloudTimestamp(updatedSec, 0)
        )
    }

    private fun jsonToChatThread(obj: JSONObject): ChatThread {
        val reportedArr = obj.optJSONArray("reportedBy") ?: JSONArray()
        val reporters = List(reportedArr.length()) { idx -> reportedArr.optString(idx) }
        val rawPhoto = if (obj.isNull("photoData")) null else obj.optString("photoData").takeIf { it.isNotBlank() }
        val rawBanner = if (obj.isNull("bannerData")) null else obj.optString("bannerData").takeIf { it.isNotBlank() }
        return ChatThread(
            id = obj.optString("id", ""),
            userId = obj.optString("userId", ""),
            name = obj.optString("name", ""),
            username = obj.optString("username", ""),
            phone = obj.optString("phone", ""),
            threadType = obj.optString("threadType", "chat"),
            bio = obj.optString("bio", ""),
            photoData = rawPhoto,
            bannerData = rawBanner,
            online = obj.optBoolean("online", false),
            typing = obj.optBoolean("typing", false),
            unreadCount = obj.optLong("unreadCount", 0L),
            lastMessageText = obj.optString("lastMessageText", ""),
            lastMessageFromMe = obj.optBoolean("lastMessageFromMe", false),
            lastMessageTimeLabel = obj.optString("lastMessageTimeLabel", ""),
            pinned = obj.optBoolean("pinned", false),
            locked = obj.optBoolean("locked", false),
            blocked = obj.optBoolean("blocked", false),
            archived = obj.optBoolean("archived", false),
            muted = obj.optBoolean("muted", false),
            disappearingSeconds = obj.optLong("disappearingSeconds", 0L),
            chatTheme = obj.optString("chatTheme", com.example.data.model.ChatThemeStyle.CLASSIC.key),
            customRenamed = obj.optBoolean("customRenamed", false),
            peerUid = obj.optString("peerUid", ""),
            isRegisteredPeer = obj.optBoolean("isRegisteredPeer", false),
            accountStatus = obj.optString("accountStatus", "active"),
            reportCount = obj.optLong("reportCount", 0L),
            reportedBy = reporters,
            lastMessageReceiptStatus = obj.optString("lastMessageReceiptStatus", MessageReceiptStatus.SENT.key),
            lastMessageId = obj.optString("lastMessageId", ""),
            hasCallHistory = obj.optBoolean("hasCallHistory", false),
            lastCallDirection = obj.optString("lastCallDirection", ""),
            lastCallTimeLabel = obj.optString("lastCallTimeLabel", ""),
            lastCallAtSec = obj.optLong("lastCallAtSec", 0L),
            createdAt = CloudTimestamp(obj.optLong("createdAtSec", 0L), 0),
            updatedAt = CloudTimestamp(obj.optLong("updatedAtSec", 0L), 0)
        )
    }

    private fun jsonToStoryItem(
        obj: JSONObject,
        fallbackName: String,
        fallbackUsername: String,
        fallbackPhoto: String?
    ): StoryItem {
        val rawAuthorPhoto = if (obj.isNull("authorPhotoData")) null else obj.optString("authorPhotoData").takeIf { it.isNotBlank() }
        val createdMs = obj.optLong("createdAtMs", 0L)
        val viewedArr = obj.optJSONArray("viewedByUids")
        val viewedList = if (viewedArr != null) {
            buildList {
                for (i in 0 until viewedArr.length()) {
                    viewedArr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
        } else emptyList()
        val likedArr = obj.optJSONArray("likedByUids")
        val likedList = if (likedArr != null) {
            buildList {
                for (i in 0 until likedArr.length()) {
                    likedArr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
        } else emptyList()
        return StoryItem(
            id = obj.optString("id", ""),
            userId = obj.optString("userId", ""),
            authorName = obj.optString("authorName", fallbackName).ifBlank { fallbackName },
            authorUsername = obj.optString("authorUsername", fallbackUsername).ifBlank { fallbackUsername },
            authorPhotoData = fallbackPhoto ?: rawAuthorPhoto,
            mediaData = obj.optString("mediaData", ""),
            mediaType = obj.optString("mediaType", "image").ifBlank { "image" },
            caption = obj.optString("caption", ""),
            storyFont = StoryFontStyle.fromKey(obj.optString("storyFont", StoryFontStyle.NOTO_NASTALIQ.key)).key,
            musicTag = obj.optString("musicTag", ""),
            overlayText = obj.optString("overlayText", ""),
            overlayColorHex = obj.optLong("overlayColorHex", 0xFFFFFFFFL),
            overlayYFraction = obj.optDouble("overlayYFraction", 0.5),
            overlayXFraction = obj.optDouble("overlayXFraction", 0.5),
            stickersJson = obj.optString("stickersJson", ""),
            drawingJson = obj.optString("drawingJson", ""),
            cropMode = obj.optString("cropMode", "crop"),
            rotationDegrees = obj.optLong("rotationDegrees", 0L),
            viewedByUids = viewedList,
            likedByUids = likedList,
            createdAtMs = createdMs,
            expiresAtMs = obj.optLong("expiresAtMs", createdMs + STORY_DURATION_MS),
            createdAt = CloudTimestamp(createdMs / 1000L, 0)
        )
    }

    private fun jsonToChatMessage(obj: JSONObject): ChatMessage {
        val rawMedia = if (obj.isNull("mediaData")) null else obj.optString("mediaData").takeIf { it.isNotBlank() }
        val rawReplyText = if (obj.isNull("replyToText")) null else obj.optString("replyToText").takeIf { it.isNotBlank() }
        val rawReplySender = if (obj.isNull("replyToSender")) null else obj.optString("replyToSender").takeIf { it.isNotBlank() }
        val rawReplyMsgId = if (obj.isNull("replyToMessageId")) null else obj.optString("replyToMessageId").takeIf { it.isNotBlank() }
        val stableId = obj.optCleanString("id").ifBlank {
            obj.optCleanString("senderMessageId").ifBlank {
                "m_${obj.optLong("createdAtSec", 0L)}_${obj.optString("sender", "me")}_${obj.optString("text", "").hashCode()}"
            }
        }
        return ChatMessage(
            id = stableId,
            userId = obj.optString("userId", ""),
            contactId = obj.optString("contactId", ""),
            sender = obj.optString("sender", "me"),
            text = obj.optString("text", ""),
            messageType = obj.optString("messageType", "text"),
            mediaData = rawMedia,
            durationSec = obj.optLong("durationSec", 0L),
            expiresAtMs = obj.optLong("expiresAtMs", 0L),
            replyToText = rawReplyText,
            replyToSender = rawReplySender,
            replyToMessageId = rawReplyMsgId,
            timeLabel = obj.optString("timeLabel", ""),
            aiGenerated = obj.optBoolean("aiGenerated", false),
            receiptStatus = obj.optString("receiptStatus", MessageReceiptStatus.SENT.key),
            isOneSeen = obj.optBoolean("isOneSeen", obj.optBoolean("oneSeen", false)),
            isOpened = obj.optBoolean("isOpened", obj.optBoolean("opened", false)),
            senderMessageId = if (obj.isNull("senderMessageId")) null else obj.optString("senderMessageId").takeIf { it.isNotBlank() },
            senderContactId = if (obj.isNull("senderContactId")) null else obj.optString("senderContactId").takeIf { it.isNotBlank() },
            createdAt = CloudTimestamp(obj.optLong("createdAtSec", 0L), 0)
        )
    }

    suspend fun deleteMessage(
        usernameKey: String,
        contactId: String,
        messageId: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@runCatching
                val account = root.optJSONObject(accountKey) ?: return@runCatching
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val messagesObj = account.optJSONObject("messages") ?: JSONObject()

                var targetContactUid = ""
                var targetContactHandle = ""
                val contactsArr = account.optJSONArray("contacts")
                if (contactsArr != null) {
                    for (i in 0 until contactsArr.length()) {
                        val c = contactsArr.optJSONObject(i) ?: continue
                        val cid = c.optString("id")
                        if (cid == effectiveContactId || cid == contactId) {
                            targetContactUid = c.optString("peerUid", "")
                            targetContactHandle = c.optString("username", "")
                            break
                        }
                    }
                }

                val idsToRecord = linkedSetOf(messageId)
                var removedCaller = false
                for (cidKey in listOf(effectiveContactId, contactId).distinct()) {
                    val msgArr = messagesObj.optJSONArray(cidKey) ?: continue
                    val newArr = JSONArray()
                    var changedCid = false
                    for (i in 0 until msgArr.length()) {
                        val m = msgArr.optJSONObject(i) ?: continue
                        val mId = m.optString("id")
                        val sId = m.optString("senderMessageId")
                        if (mId == messageId || (sId.isNotBlank() && sId == messageId)) {
                            if (mId.isNotBlank()) idsToRecord.add(mId)
                            if (sId.isNotBlank()) idsToRecord.add(sId)
                            changedCid = true
                            removedCaller = true
                        } else {
                            newArr.put(m)
                        }
                    }
                    if (changedCid) {
                        messagesObj.put(cidKey, newArr)
                        refreshContactPreviewFromMessagesUnlocked(account, cidKey)
                    }
                }

                val prevCallerDeletedCount = account.optJSONArray("deletedMessageIds")?.length() ?: 0
                recordDeletedMessageIdsUnlocked(account, idsToRecord)
                val callerDeletedChanged = (account.optJSONArray("deletedMessageIds")?.length() ?: 0) != prevCallerDeletedCount
                if (removedCaller) {
                    account.put("messages", messagesObj)
                }
                if (removedCaller || callerDeletedChanged) {
                    root.put(accountKey, account)
                }

                // Mirror permanent deletion to the matching local peer account (and any peer holding matching message IDs)
                var peerModified = false
                val explicitPeerKeys = buildSet {
                    if (targetContactUid.isNotBlank()) {
                        findAccountKeyByUsernameUnlocked(root, targetContactUid)?.let { add(it) }
                    }
                    if (targetContactHandle.isNotBlank()) {
                        findAccountKeyByUsernameUnlocked(root, targetContactHandle)?.let { add(it) }
                    }
                }
                val rootKeys = root.keys()
                while (rootKeys.hasNext()) {
                    val peerKey = rootKeys.next()
                    if (peerKey == accountKey) continue
                    val peerAcc = root.optJSONObject(peerKey) ?: continue
                    val peerMsgsObj = peerAcc.optJSONObject("messages")
                    var thisPeerChanged = false
                    val touchedPeerCids = mutableListOf<String>()
                    if (peerMsgsObj != null) {
                        val peerMsgKeys = peerMsgsObj.keys()
                        while (peerMsgKeys.hasNext()) {
                            val pCid = peerMsgKeys.next()
                            val pArr = peerMsgsObj.optJSONArray(pCid) ?: continue
                            val pNewArr = JSONArray()
                            var changedInPeerThread = false
                            for (i in 0 until pArr.length()) {
                                val pm = pArr.optJSONObject(i) ?: continue
                                val pmId = pm.optString("id")
                                val psId = pm.optString("senderMessageId")
                                if (idsToRecord.contains(pmId) || (psId.isNotBlank() && idsToRecord.contains(psId))) {
                                    changedInPeerThread = true
                                    thisPeerChanged = true
                                    if (pmId.isNotBlank()) idsToRecord.add(pmId)
                                    if (psId.isNotBlank()) idsToRecord.add(psId)
                                } else {
                                    pNewArr.put(pm)
                                }
                            }
                            if (changedInPeerThread) {
                                peerMsgsObj.put(pCid, pNewArr)
                                touchedPeerCids.add(pCid)
                            }
                        }
                    }
                    val isExplicitPeer = explicitPeerKeys.contains(peerKey)
                    if (thisPeerChanged || isExplicitPeer) {
                        val prevPeerDelCount = peerAcc.optJSONArray("deletedMessageIds")?.length() ?: 0
                        recordDeletedMessageIdsUnlocked(peerAcc, idsToRecord)
                        val peerDelChanged = (peerAcc.optJSONArray("deletedMessageIds")?.length() ?: 0) != prevPeerDelCount
                        for (pCid in touchedPeerCids) {
                            refreshContactPreviewFromMessagesUnlocked(peerAcc, pCid)
                        }
                        if (thisPeerChanged && peerMsgsObj != null) {
                            peerAcc.put("messages", peerMsgsObj)
                        }
                        if (thisPeerChanged || peerDelChanged) {
                            root.put(peerKey, peerAcc)
                            peerModified = true
                        }
                    }
                }

                if (removedCaller || callerDeletedChanged || peerModified) {
                    writeRootUnlocked(
                        root = root,
                        notifyProfile = false,
                        notifyContacts = true,
                        notifyMessages = true,
                        notifyStories = false
                    )
                }
            }
        }
    }

    suspend fun getAccountContactsAndMessages(
        usernameInput: String
    ): Pair<List<ChatThread>, Map<String, List<ChatMessage>>> = withContext(Dispatchers.IO) {
        val clean = NomiChatRepository.normalizeUsername(usernameInput).take(40)
        if (clean.isBlank()) return@withContext Pair(emptyList(), emptyMap())
        mutex.withLock {
            val root = readRootUnlocked()
            val key = findAccountKeyByUsernameUnlocked(root, clean) ?: return@withContext Pair(emptyList(), emptyMap())
            val account = root.optJSONObject(key) ?: return@withContext Pair(emptyList(), emptyMap())

            val contactsList = mutableListOf<ChatThread>()
            val contactsArr = account.optJSONArray("contacts")
            if (contactsArr != null) {
                for (i in 0 until contactsArr.length()) {
                    val cObj = contactsArr.optJSONObject(i) ?: continue
                    contactsList.add(jsonToChatThread(cObj))
                }
            }

            val messagesMap = mutableMapOf<String, List<ChatMessage>>()
            val messagesObj = account.optJSONObject("messages")
            if (messagesObj != null) {
                val keys = messagesObj.keys()
                while (keys.hasNext()) {
                    val cId = keys.next()
                    val mArr = messagesObj.optJSONArray(cId) ?: continue
                    val mList = mutableListOf<ChatMessage>()
                    for (i in 0 until mArr.length()) {
                        val mObj = mArr.optJSONObject(i) ?: continue
                        mList.add(jsonToChatMessage(mObj))
                    }
                    messagesMap[cId] = mList
                }
            }

            Pair(contactsList, messagesMap)
        }
    }

    suspend fun importContactsAndMessages(
        usernameInput: String,
        contacts: List<ChatThread>,
        messagesMap: Map<String, List<ChatMessage>>
    ) = withContext(Dispatchers.IO) {
        val clean = NomiChatRepository.normalizeUsername(usernameInput).take(40)
        if (clean.isBlank()) return@withContext
        mutex.withLock {
            val root = readRootUnlocked()
            val key = findAccountKeyByUsernameUnlocked(root, clean) ?: clean
            val account = root.optJSONObject(key) ?: JSONObject().apply {
                put("userId", clean)
                put("username", clean)
                put("displayName", clean)
                put("accountStatus", "active")
            }

            val existingContactsArr = account.optJSONArray("contacts") ?: JSONArray()
            val contactMap = mutableMapOf<String, JSONObject>()
            for (i in 0 until existingContactsArr.length()) {
                val c = existingContactsArr.optJSONObject(i) ?: continue
                val id = c.optString("id")
                if (id.isNotBlank()) contactMap[id] = c
            }
            for (c in contacts) {
                contactMap[c.id] = chatThreadToJson(c)
            }
            val newContactsArr = JSONArray()
            contactMap.values.forEach { newContactsArr.put(it) }
            account.put("contacts", newContactsArr)

            val existingMessagesObj = account.optJSONObject("messages") ?: JSONObject()
            for ((contactId, msgList) in messagesMap) {
                val existingMsgArr = existingMessagesObj.optJSONArray(contactId) ?: JSONArray()
                val msgMap = mutableMapOf<String, JSONObject>()
                for (i in 0 until existingMsgArr.length()) {
                    val m = existingMsgArr.optJSONObject(i) ?: continue
                    val id = m.optString("id")
                    if (id.isNotBlank()) msgMap[id] = m
                }
                for (m in msgList) {
                    msgMap[m.id] = chatMessageToJson(m)
                }
                val newMsgArr = JSONArray()
                val sortedList = msgMap.values.toList().sortedBy { it.optLong("createdAtSec", 0L) }
                sortedList.forEach { newMsgArr.put(it) }
                existingMessagesObj.put(contactId, newMsgArr)
            }
            account.put("messages", existingMessagesObj)
            consolidateDuplicateChatThreadsUnlocked(root, key, account)

            root.put(key, account)
            writeRootUnlocked(root)
        }
    }

    private fun chatThreadToJson(thread: ChatThread): JSONObject {
        return JSONObject().apply {
            put("id", thread.id)
            put("userId", thread.userId)
            put("name", thread.name)
            put("username", thread.username)
            put("phone", thread.phone)
            put("threadType", thread.threadType)
            put("bio", thread.bio)
            if (!thread.photoData.isNullOrBlank()) put("photoData", thread.photoData) else put("photoData", JSONObject.NULL)
            if (!thread.bannerData.isNullOrBlank()) put("bannerData", thread.bannerData) else put("bannerData", JSONObject.NULL)
            put("online", thread.online)
            put("typing", thread.typing)
            put("unreadCount", thread.unreadCount)
            put("lastMessageText", thread.lastMessageText)
            put("lastMessageFromMe", thread.lastMessageFromMe)
            put("lastMessageTimeLabel", thread.lastMessageTimeLabel)
            put("pinned", thread.pinned)
            put("locked", thread.locked)
            put("blocked", thread.blocked)
            put("archived", thread.archived)
            put("muted", thread.muted)
            put("disappearingSeconds", thread.disappearingSeconds)
            put("chatTheme", thread.chatTheme)
            put("customRenamed", thread.customRenamed)
            put("peerUid", thread.peerUid)
            put("isRegisteredPeer", thread.isRegisteredPeer)
            put("accountStatus", thread.accountStatus)
            put("reportCount", thread.reportCount)
            val repArr = JSONArray()
            thread.reportedBy.forEach { repArr.put(it) }
            put("reportedBy", repArr)
            put("lastMessageReceiptStatus", thread.lastMessageReceiptStatus)
            put("lastMessageId", thread.lastMessageId)
            put("hasCallHistory", thread.hasCallHistory)
            put("lastCallDirection", thread.lastCallDirection)
            put("lastCallTimeLabel", thread.lastCallTimeLabel)
            put("lastCallAtSec", thread.lastCallAtSec)
            put("createdAtSec", thread.createdAt?.seconds ?: (System.currentTimeMillis() / 1000L))
            put("updatedAtSec", thread.updatedAt?.seconds ?: (System.currentTimeMillis() / 1000L))
        }
    }

    private fun chatMessageToJson(msg: ChatMessage): JSONObject {
        return JSONObject().apply {
            put("id", msg.id)
            put("userId", msg.userId)
            put("contactId", msg.contactId)
            put("sender", msg.sender)
            put("text", msg.text)
            put("messageType", msg.messageType)
            if (!msg.mediaData.isNullOrBlank()) put("mediaData", msg.mediaData) else put("mediaData", JSONObject.NULL)
            put("durationSec", msg.durationSec)
            put("expiresAtMs", msg.expiresAtMs)
            put("timeLabel", msg.timeLabel)
            put("aiGenerated", msg.aiGenerated)
            put("receiptStatus", msg.receiptStatus)
            put("isOneSeen", msg.isOneSeen)
            put("oneSeen", msg.isOneSeen)
            put("isOpened", msg.isOpened)
            put("opened", msg.isOpened)
            if (!msg.replyToText.isNullOrBlank()) put("replyToText", msg.replyToText) else put("replyToText", JSONObject.NULL)
            if (!msg.replyToSender.isNullOrBlank()) put("replyToSender", msg.replyToSender) else put("replyToSender", JSONObject.NULL)
            if (!msg.replyToMessageId.isNullOrBlank()) put("replyToMessageId", msg.replyToMessageId) else put("replyToMessageId", JSONObject.NULL)
            if (!msg.senderMessageId.isNullOrBlank()) put("senderMessageId", msg.senderMessageId) else put("senderMessageId", JSONObject.NULL)
            if (!msg.senderContactId.isNullOrBlank()) put("senderContactId", msg.senderContactId) else put("senderContactId", JSONObject.NULL)
            put("createdAtSec", msg.createdAt?.seconds ?: (System.currentTimeMillis() / 1000L))
        }
    }

    private fun findExistingGoogleKeyUnlocked(
        root: JSONObject,
        uid: String,
        email: String,
        legacyUid: String = ""
    ): String? {
        val cleanUid = uid.trim()
        val cleanLegacyUid = legacyUid.trim()
        val cleanEmail = email.trim()
        var existingKey: String? = if (cleanUid.isNotBlank()) findAccountKeyByUsernameUnlocked(root, cleanUid) else null
        if (existingKey == null && cleanLegacyUid.isNotBlank()) {
            existingKey = findAccountKeyByUsernameUnlocked(root, cleanLegacyUid)
        }
        if (existingKey == null && (cleanEmail.isNotBlank() || cleanLegacyUid.isNotBlank() || cleanUid.isNotBlank())) {
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                val storedLegacy = obj.optString("legacyUserId", "")
                if ((cleanEmail.isNotBlank() && obj.optString("email", "").equals(cleanEmail, ignoreCase = true)) ||
                    (cleanLegacyUid.isNotBlank() && storedLegacy == cleanLegacyUid) ||
                    (cleanUid.isNotBlank() && storedLegacy == cleanUid)
                ) {
                    existingKey = k
                    break
                }
            }
        }
        return existingKey
    }

    private fun buildExistingGoogleAuthResultUnlocked(
        root: JSONObject,
        existingKey: String,
        fallbackName: String,
        email: String,
        emailVerified: Boolean,
        fallbackDob: String = "2000-01-01",
        canonicalUid: String = ""
    ): NomiChatRepository.UsernameAuthResult {
        val acc = root.optJSONObject(existingKey)!!
        val status = acc.optString("accountStatus", "active")
        val bannedByAdmin = acc.optBoolean("bannedByAdmin", false)
        val resolvedHandle = acc.optString("username", existingKey).ifBlank { existingKey }
        val resolvedName = acc.optString("displayName", fallbackName).ifBlank { fallbackName }
        val photo = if (acc.isNull("photoData")) null else acc.optString("photoData").takeIf { it.isNotBlank() }
        val currentUserId = acc.optString("userId", existingKey).ifBlank { existingKey }
        val effectiveUserId = if (canonicalUid.isNotBlank() && !canonicalUid.startsWith("gusr_")) {
            if (currentUserId.isNotBlank() && currentUserId != canonicalUid) {
                acc.put("legacyUserId", currentUserId)
            }
            acc.put("userId", canonicalUid)
            canonicalUid
        } else {
            currentUserId
        }
        if (status == "banned" || bannedByAdmin) {
            return NomiChatRepository.UsernameAuthResult.Banned(
                userId = effectiveUserId,
                username = resolvedHandle,
                displayName = resolvedName,
                photoData = photo
            )
        }
        val cleanEmail = email.trim()
        if (cleanEmail.isNotBlank()) acc.put("email", cleanEmail)
        if (emailVerified && isAdminEmail(cleanEmail)) {
            acc.put("verified", true)
        }
        acc.put("provider", "google")
        acc.put("online", acc.optBoolean("showOnlineStatus", true))
        acc.put("updatedAtSec", System.currentTimeMillis() / 1000L)
        root.put(existingKey, acc)
        writeRootUnlocked(root)
        val resolvedEmail = acc.optString("email", cleanEmail).ifBlank { cleanEmail }
        return NomiChatRepository.UsernameAuthResult.Success(
            userId = effectiveUserId,
            username = resolvedHandle,
            displayName = resolvedName,
            dob = acc.optString("dob", fallbackDob).ifBlank { fallbackDob },
            email = resolvedEmail,
            emailVerified = emailVerified || (acc.optBoolean("verified", false) && isAdminEmail(resolvedEmail)),
            isNewUser = false
        )
    }

    suspend fun findExistingGoogleAccount(
        uid: String,
        email: String,
        legacyUid: String = ""
    ): UserProfile? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val root = readRootUnlocked()
            val existingKey = findExistingGoogleKeyUnlocked(root, uid, email, legacyUid) ?: return@withLock null
            val obj = root.optJSONObject(existingKey) ?: return@withLock null
            jsonToUserProfile(obj)
        }
    }

    suspend fun signInExistingGoogleAccount(
        uid: String,
        displayName: String,
        email: String,
        emailVerified: Boolean,
        legacyUid: String = ""
    ): NomiChatRepository.UsernameAuthResult? = withContext(Dispatchers.IO) {
        val cleanEmail = email.trim()
        val cleanName = displayName.trim().ifBlank {
            cleanEmail.substringBefore('@').ifBlank { "Neon User" }
        }.take(60)
        mutex.withLock {
            val root = readRootUnlocked()
            val existingKey = findExistingGoogleKeyUnlocked(root, uid, cleanEmail, legacyUid) ?: return@withLock null
            buildExistingGoogleAuthResultUnlocked(
                root = root,
                existingKey = existingKey,
                fallbackName = cleanName,
                email = cleanEmail,
                emailVerified = emailVerified,
                canonicalUid = uid.trim()
            )
        }
    }

    suspend fun registerNewGoogleAccount(
        uid: String,
        displayName: String,
        email: String,
        emailVerified: Boolean,
        preferredUsername: String = "",
        preferredDob: String = "2000-01-01",
        legacyUid: String = ""
    ): NomiChatRepository.UsernameAuthResult = withContext(Dispatchers.IO) {
        val cleanUid = uid.trim().ifBlank { "google_${UUID.randomUUID().toString().take(12)}" }
        val cleanEmail = email.trim()
        val cleanName = displayName.trim().ifBlank {
            cleanEmail.substringBefore('@').ifBlank { "Neon User" }
        }.take(60)
        val cleanDob = preferredDob.trim().ifBlank { "2000-01-01" }.take(20)

        mutex.withLock {
            val root = readRootUnlocked()
            val existingKey = findExistingGoogleKeyUnlocked(root, cleanUid, cleanEmail, legacyUid)
            if (existingKey != null) {
                return@withContext buildExistingGoogleAuthResultUnlocked(
                    root = root,
                    existingKey = existingKey,
                    fallbackName = cleanName,
                    email = cleanEmail,
                    emailVerified = emailVerified,
                    fallbackDob = cleanDob,
                    canonicalUid = cleanUid
                )
            }

            val baseHandle = NomiChatRepository.normalizeUsername(
                preferredUsername.ifBlank { cleanEmail.substringBefore('@') }.ifBlank { cleanName }
            ).ifBlank { "user_${cleanUid.takeLast(5).lowercase()}" }.take(34)
            var candidateHandle = baseHandle
            var suffix = 1
            val retired = readRetiredUsernamesUnlocked()
            while (findAccountKeyByUsernameUnlocked(root, candidateHandle) != null || retired.contains(candidateHandle)) {
                candidateHandle = "${baseHandle.take(30)}_${suffix++}"
            }
            val nowSec = System.currentTimeMillis() / 1000L
            val accountJson = JSONObject().apply {
                put("userId", cleanUid)
                if (legacyUid.isNotBlank() && legacyUid != cleanUid) {
                    put("legacyUserId", legacyUid)
                }
                put("displayName", cleanName)
                put("username", candidateHandle)
                put("email", cleanEmail)
                put("bio", "Dream Big... 💚")
                put("dob", cleanDob)
                put("provider", "google")
                put("photoData", JSONObject.NULL)
                put("bannerData", JSONObject.NULL)
                put("profileVisibility", ProfileVisibilityMode.EVERYONE.key)
                put("allowedViewerUids", JSONArray())
                put("maxProfileViewers", 0L)
                put("online", true)
                put("showOnlineStatus", true)
                put("verified", emailVerified && isAdminEmail(cleanEmail))
                put("accountStatus", "active")
                put("bannedByAdmin", false)
                put("reportCount", 0L)
                put("createdAtSec", nowSec)
                put("updatedAtSec", nowSec)
                put(
                    "settings",
                    JSONObject().apply {
                        put("themeMode", ThemeMode.LIGHT.name)
                        put("notificationsEnabled", true)
                        put("smartAiEnabled", true)
                        put("appLockPinHash", "")
                    }
                )
                put("contacts", JSONArray())
                put("messages", JSONObject())
                put("deletedIds", JSONArray())
                put("stories", JSONArray())
            }
            root.put(cleanUid, accountJson)
            writeRootUnlocked(root)
            NomiChatRepository.UsernameAuthResult.Success(
                userId = cleanUid,
                username = candidateHandle,
                displayName = cleanName,
                dob = cleanDob,
                email = cleanEmail,
                emailVerified = emailVerified,
                isNewUser = true
            )
        }
    }

    suspend fun upsertGoogleAccount(
        uid: String,
        displayName: String,
        email: String,
        emailVerified: Boolean,
        preferredUsername: String = "",
        preferredDob: String = "2000-01-01",
        legacyUid: String = ""
    ): NomiChatRepository.UsernameAuthResult {
        return signInExistingGoogleAccount(
            uid = uid,
            displayName = displayName,
            email = email,
            emailVerified = emailVerified,
            legacyUid = legacyUid
        ) ?: registerNewGoogleAccount(
            uid = uid,
            displayName = displayName,
            email = email,
            emailVerified = emailVerified,
            preferredUsername = preferredUsername,
            preferredDob = preferredDob,
            legacyUid = legacyUid
        )
    }

    suspend fun findAccountSummary(identifier: String): Triple<String, String, String>? = withContext(Dispatchers.IO) {
        val clean = identifier.trim()
        if (clean.isBlank()) return@withContext null
        mutex.withLock {
            val root = readRootUnlocked()
            val key = findAccountKeyByUsernameUnlocked(root, clean) ?: return@withContext null
            val obj = root.optJSONObject(key) ?: return@withContext null
            Triple(
                obj.optString("userId", key),
                obj.optString("username", key),
                obj.optString("displayName", obj.optString("username", key))
            )
        }
    }

    suspend fun getAccountSnapshot(identifier: String): UserProfile? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val root = readRootUnlocked()
            val key = findAccountKeyByUsernameUnlocked(root, identifier) ?: return@withLock null
            val obj = root.optJSONObject(key) ?: return@withLock null
            jsonToUserProfile(obj)
        }
    }

    suspend fun exportAccountSnapshot(identifier: String): JSONObject? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val root = readRootUnlocked()
            val key = findAccountKeyByUsernameUnlocked(root, identifier) ?: return@withLock null
            val obj = root.optJSONObject(key) ?: return@withLock null
            JSONObject(obj.toString())
        }
    }

    suspend fun rollbackAccountByUsername(usernameInput: String) = withContext(Dispatchers.IO) {
        val cleanHandle = NomiChatRepository.normalizeUsername(usernameInput).take(40)
        if (cleanHandle.isBlank()) return@withContext
        mutex.withLock {
            val root = readRootUnlocked()
            val key = findAccountKeyByUsernameUnlocked(root, cleanHandle) ?: return@withLock
            root.remove(key)
            writeRootUnlocked(root)
        }
    }

    suspend fun restoreAccountFromRemoteSnapshot(
        payload: JSONObject,
        rawPasswordFallback: String? = null
    ): LocalAuthOutcome = withContext(Dispatchers.IO) {
        val accountObj = payload.optJSONObject("account") ?: payload
        val profileObj = accountObj.optJSONObject("profile") ?: payload.optJSONObject("profile")

        val rawHandle = accountObj.optCleanString("username")
            .ifBlank { profileObj?.optCleanString("username").orEmpty() }
            .ifBlank { payload.optCleanString("username") }
        val cleanHandle = NomiChatRepository.normalizeUsername(rawHandle).take(40)
        val rawUid = accountObj.optCleanString("userId")
            .ifBlank { profileObj?.optCleanString("userId").orEmpty() }
            .ifBlank { payload.optCleanString("userId") }
            .ifBlank { cleanHandle }

        if (cleanHandle.isBlank() && rawUid.isBlank()) {
            return@withContext LocalAuthOutcome.Error("Account Not Found")
        }

        val rawEmail = accountObj.optCleanString("email")
            .ifBlank { profileObj?.optCleanString("email").orEmpty() }
            .ifBlank { payload.optCleanString("email") }

        val resolvedKey = mutex.withLock {
            val root = readRootUnlocked()
            var existingKey = findAccountKeyByUsernameUnlocked(root, cleanHandle)
                ?: findAccountKeyByUsernameUnlocked(root, rawUid)
            if (existingKey == null && rawEmail.isNotBlank()) {
                val keys = root.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val obj = root.optJSONObject(k) ?: continue
                    if (obj.optString("email", "").equals(rawEmail, ignoreCase = true)) {
                        existingKey = k
                        break
                    }
                }
            }
            val targetKey = existingKey ?: cleanHandle.ifBlank { rawUid }
            val current = root.optJSONObject(targetKey) ?: JSONObject()

            val displayName = accountObj.optCleanString("displayName")
                .ifBlank { profileObj?.optCleanString("displayName").orEmpty() }
                .ifBlank { current.optCleanString("displayName") }
                .ifBlank { cleanHandle }
            val dob = accountObj.optCleanString("dob")
                .ifBlank { profileObj?.optCleanString("dob").orEmpty() }
                .ifBlank { current.optCleanString("dob", "2000-01-01") }
            val bio = accountObj.optCleanString("bio")
                .ifBlank { profileObj?.optCleanString("bio").orEmpty() }
                .ifBlank { current.optCleanString("bio", "Dream Big... 💚") }
            val email = rawEmail.ifBlank { current.optCleanString("email") }
            val provider = accountObj.optCleanString("provider")
                .ifBlank { current.optCleanString("provider", "username") }
            val status = accountObj.optCleanString("accountStatus")
                .ifBlank { profileObj?.optCleanString("accountStatus").orEmpty() }
                .ifBlank { current.optCleanString("accountStatus", "active") }
            val bannedByAdmin = accountObj.optBoolean("bannedByAdmin", false) ||
                (profileObj?.optBoolean("bannedByAdmin", false) == true)

            var salt = accountObj.optCleanString("passwordSalt")
                .ifBlank { current.optCleanString("passwordSalt") }
            var hash = accountObj.optCleanString("passwordHash")
                .ifBlank { current.optCleanString("passwordHash") }
            if ((salt.isBlank() || hash.isBlank()) && !rawPasswordFallback.isNullOrEmpty()) {
                salt = PasswordHasher.generateSalt()
                hash = PasswordHasher.hashPassword(rawPasswordFallback, salt)
            }

            current.put("userId", rawUid.ifBlank { targetKey })
            current.put("username", cleanHandle.ifBlank { targetKey })
            current.put("displayName", displayName)
            current.put("dob", dob)
            current.put("bio", bio)
            if (email.isNotBlank()) current.put("email", email)
            current.put("provider", provider)
            if (salt.isNotBlank()) current.put("passwordSalt", salt)
            if (hash.isNotBlank()) current.put("passwordHash", hash)
            current.put("accountStatus", status)
            current.put("bannedByAdmin", bannedByAdmin)
            current.put("online", true)
            current.put(
                "showOnlineStatus",
                accountObj.optBoolean(
                    "showOnlineStatus",
                    profileObj?.optBoolean("showOnlineStatus", current.optBoolean("showOnlineStatus", true)) ?: true
                )
            )
            current.put(
                "verified",
                current.optBoolean("verified", false) ||
                    accountObj.optBoolean(
                        "verified",
                        profileObj?.optBoolean("verified", false) ?: false
                    )
            )
            val photoData = accountObj.optNullableCleanString("photoData")
                ?: profileObj?.optNullableCleanString("photoData")
                ?: current.optNullableCleanString("photoData")
            current.put("photoData", photoData ?: JSONObject.NULL)
            val bannerData = accountObj.optNullableCleanString("bannerData")
                ?: profileObj?.optNullableCleanString("bannerData")
                ?: current.optNullableCleanString("bannerData")
            current.put("bannerData", bannerData ?: JSONObject.NULL)

            val remoteSettings = accountObj.optJSONObject("settings") ?: payload.optJSONObject("settings")
            if (remoteSettings != null) {
                current.put("settings", JSONObject(remoteSettings.toString()))
            } else if (!current.has("settings")) {
                current.put(
                    "settings",
                    JSONObject().apply {
                        put("themeMode", ThemeMode.LIGHT.name)
                        put("notificationsEnabled", true)
                        put("smartAiEnabled", true)
                        put("appLockPinHash", "")
                    }
                )
            }
            if (!current.has("contacts")) current.put("contacts", JSONArray())
            if (!current.has("messages")) current.put("messages", JSONObject())
            if (!current.has("stories")) current.put("stories", JSONArray())
            if (!current.has("deletedIds")) current.put("deletedIds", JSONArray())
            val remoteViews = accountObj.optJSONArray("profileViews") ?: payload.optJSONArray("profileViews")
            if (remoteViews != null && remoteViews.length() > 0) {
                current.put("profileViews", remoteViews)
            } else if (!current.has("profileViews")) {
                current.put("profileViews", JSONArray())
            }
            current.put("updatedAtSec", System.currentTimeMillis() / 1000L)

            if (cleanHandle.isNotBlank() && status != "banned" && !bannedByAdmin) {
                unretireUsernameUnlocked(cleanHandle)
            }
            root.put(targetKey, current)
            writeRootUnlocked(root)

            if (status == "banned" || bannedByAdmin) {
                return@withContext LocalAuthOutcome.Banned("Your ID is banned")
            }
            targetKey
        }

        // Merge any remote contacts/messages/stories snapshot if present
        val syncSnapshotPayload = JSONObject().apply {
            (accountObj.optJSONObject("profile") ?: profileObj)?.let { put("profile", it) }
            (accountObj.optJSONArray("contacts") ?: payload.optJSONArray("contacts"))?.let { put("contacts", it) }
            (accountObj.optJSONObject("messages") ?: payload.optJSONObject("messages"))?.let { put("messages", it) }
        }
        if (syncSnapshotPayload.length() > 0) {
            applyRemoteFullSyncSnapshot(resolvedKey, syncSnapshotPayload)
        }
        (accountObj.optJSONArray("stories") ?: payload.optJSONArray("stories"))?.let { storiesArr ->
            mutex.withLock {
                val root = readRootUnlocked()
                val acc = root.optJSONObject(resolvedKey)
                if (acc != null && storiesArr.length() > 0) {
                    acc.put("stories", storiesArr)
                    root.put(resolvedKey, acc)
                    writeRootUnlocked(root, notifyProfile = false, notifyContacts = false, notifyMessages = false, notifyStories = true)
                }
            }
        }
        LocalAuthOutcome.Success(resolvedKey)
    }

    suspend fun getThreadSnapshot(userKey: String, contactId: String): ChatThread? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val root = readRootUnlocked()
            val key = findAccountKeyByUsernameUnlocked(root, userKey) ?: return@withLock null
            val acc = root.optJSONObject(key) ?: return@withLock null
            val effectiveContactId = resolveContactIdUnlocked(acc, contactId)
            val arr = acc.optJSONArray("contacts") ?: return@withLock null
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("id") == effectiveContactId) return@withLock jsonToChatThread(obj)
            }
            null
        }
    }

    suspend fun getContactsSnapshot(userKey: String): List<ChatThread> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val root = readRootUnlocked()
            val key = findAccountKeyByUsernameUnlocked(root, userKey) ?: return@withLock emptyList()
            val acc = root.optJSONObject(key) ?: return@withLock emptyList()
            val arr = acc.optJSONArray("contacts") ?: return@withLock emptyList()
            val result = mutableListOf<ChatThread>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                result.add(jsonToChatThread(obj))
            }
            result
        }
    }

    suspend fun getLastSentMessageSnapshot(userKey: String, contactId: String): ChatMessage? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val root = readRootUnlocked()
            val key = findAccountKeyByUsernameUnlocked(root, userKey) ?: return@withLock null
            val acc = root.optJSONObject(key) ?: return@withLock null
            val effectiveContactId = resolveContactIdUnlocked(acc, contactId)
            val arr = acc.optJSONObject("messages")?.optJSONArray(effectiveContactId) ?: return@withLock null
            for (i in arr.length() - 1 downTo 0) {
                val obj = arr.optJSONObject(i) ?: continue
                return@withLock jsonToChatMessage(obj)
            }
            null
        }
    }

    private fun readModerationAlertsUnlocked(): JSONArray {
        if (!moderationFile.exists()) return JSONArray()
        return runCatching {
            val raw = moderationFile.readText()
            if (raw.isBlank()) JSONArray() else JSONArray(raw)
        }.getOrElse { JSONArray() }
    }

    private fun writeModerationAlertsUnlocked(arr: JSONArray) {
        moderationFile.writeText(arr.toString())
        moderationTick.value = moderationTick.value + 1L
    }

    suspend fun appendModerationAlert(
        alertType: String,
        reportedUid: String,
        reportedUsername: String,
        reportedDisplayName: String,
        reporterUid: String,
        reporterUsername: String,
        reason: String,
        appealMessage: String = "",
        aiRecommendation: String = "KEEP_BANNED",
        aiRiskLevel: String = "MEDIUM",
        aiAnalysis: String = "",
        aiPrompt: String = "",
        alertId: String = "${alertType}_${reportedUsername}_${System.currentTimeMillis()}"
    ): ModerationAlert = withContext(Dispatchers.IO) {
        val nowMs = System.currentTimeMillis()
        val obj = JSONObject().apply {
            put("id", alertId)
            put("alertType", alertType)
            put("reportedUid", reportedUid)
            put("reportedUsername", reportedUsername)
            put("reportedDisplayName", reportedDisplayName)
            put("reporterUid", reporterUid)
            put("reporterUsername", reporterUsername)
            put("reason", reason.take(240))
            put("appealMessage", appealMessage.take(600))
            put("aiRecommendation", aiRecommendation)
            put("aiRiskLevel", aiRiskLevel)
            put("aiAnalysis", aiAnalysis.take(400))
            put("aiPrompt", aiPrompt.take(300))
            put("status", if (alertType == "auto_permanent_ban") "auto_banned_notified" else "pending")
            put("adminEmail", ADMIN_GMAIL)
            put("createdAtMs", nowMs)
            put("resolvedAtMs", if (alertType == "auto_permanent_ban") nowMs else 0L)
        }
        mutex.withLock {
            val arr = readModerationAlertsUnlocked()
            val next = JSONArray()
            next.put(obj)
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item.optString("id") != alertId) next.put(item)
            }
            writeModerationAlertsUnlocked(next)
        }
        jsonToModerationAlert(obj)
    }

    fun observeModerationAlerts(): Flow<List<ModerationAlert>> = moderationTick.map {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val arr = readModerationAlertsUnlocked()
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        add(jsonToModerationAlert(obj))
                    }
                }.sortedByDescending { it.createdAtMs }
            }
        }
    }.distinctUntilChanged()

    fun observeAdminUsers(): Flow<List<AdminUserRecord>> = changeTick.map {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val root = readRootUnlocked()
                val keys = root.keys()
                buildList {
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val acc = root.optJSONObject(k) ?: continue
                        val uid = acc.optString("userId", k)
                        val handle = acc.optString("username", k)
                        val photo = if (acc.isNull("photoData")) null else acc.optString("photoData").takeIf { it.isNotBlank() }
                        add(
                            AdminUserRecord(
                                uid = uid,
                                username = handle,
                                displayName = acc.optString("displayName", handle),
                                email = acc.optString("email", ""),
                                photoData = photo,
                                online = acc.optBoolean("online", false),
                                verified = acc.optBoolean("verified", false),
                                accountStatus = acc.optString("accountStatus", "active"),
                                bannedByAdmin = acc.optBoolean("bannedByAdmin", false),
                                reportCount = acc.optLong("reportCount", 0L),
                                updatedAt = CloudTimestamp(acc.optLong("updatedAtSec", 0L), 0)
                            )
                        )
                    }
                }.sortedByDescending { it.updatedAt?.seconds ?: 0L }
            }
        }
    }.distinctUntilChanged()

    suspend fun ignoreModerationAlert(alertId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val arr = readModerationAlertsUnlocked()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (obj.optString("id") == alertId) {
                        obj.put("status", "ignored")
                        obj.put("adminEmail", ADMIN_GMAIL)
                        obj.put("resolvedAtMs", System.currentTimeMillis())
                        break
                    }
                }
                writeModerationAlertsUnlocked(arr)
            }
        }
    }

    suspend fun setAccountBanState(
        uid: String,
        username: String,
        banned: Boolean,
        alertIdToResolve: String = "",
        resolvedStatus: String = ""
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val key = findAccountKeyByUsernameUnlocked(root, uid)
                    ?: findAccountKeyByUsernameUnlocked(root, username)
                if (key != null) {
                    val acc = root.optJSONObject(key)
                    if (acc != null) {
                        acc.put("accountStatus", if (banned) "banned" else "active")
                        acc.put("bannedByAdmin", banned)
                        if (!banned) acc.put("reportCount", 0L)
                        acc.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                        root.put(key, acc)
                    }
                }
                val cleanHandle = NomiChatRepository.normalizeUsername(username)
                val allKeys = root.keys()
                while (allKeys.hasNext()) {
                    val k = allKeys.next()
                    val other = root.optJSONObject(k) ?: continue
                    val contacts = other.optJSONArray("contacts") ?: continue
                    var changed = false
                    for (i in 0 until contacts.length()) {
                        val c = contacts.optJSONObject(i) ?: continue
                        if ((uid.isNotBlank() && c.optString("peerUid") == uid) ||
                            (cleanHandle.isNotBlank() && c.optString("username").equals(cleanHandle, ignoreCase = true))
                        ) {
                            c.put("accountStatus", if (banned) "banned" else "active")
                            if (!banned) {
                                c.put("reportCount", 0L)
                                c.put("reportedBy", JSONArray())
                            }
                            changed = true
                        }
                    }
                    if (changed) root.put(k, other)
                }
                writeRootUnlocked(root)

                val alerts = readModerationAlertsUnlocked()
                var alertsChanged = false
                val targetStatus = resolvedStatus.ifBlank { if (banned) "banned" else "recovered" }
                val nowMs = System.currentTimeMillis()
                for (i in 0 until alerts.length()) {
                    val obj = alerts.optJSONObject(i) ?: continue
                    val matchId = alertIdToResolve.isNotBlank() && obj.optString("id") == alertIdToResolve
                    val matchUser = (uid.isNotBlank() && obj.optString("reportedUid") == uid) ||
                        (cleanHandle.isNotBlank() && obj.optString("reportedUsername").equals(cleanHandle, ignoreCase = true))
                    if (matchId || matchUser) {
                        obj.put("status", targetStatus)
                        obj.put("adminEmail", ADMIN_GMAIL)
                        obj.put("resolvedAtMs", nowMs)
                        alertsChanged = true
                    }
                }
                if (alertsChanged) writeModerationAlertsUnlocked(alerts)
            }
        }
    }

    suspend fun setAccountVerifiedState(
        uid: String,
        username: String,
        verified: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val key = findAccountKeyByUsernameUnlocked(root, uid)
                    ?: findAccountKeyByUsernameUnlocked(root, username)
                if (key != null) {
                    val acc = root.optJSONObject(key)
                    if (acc != null) {
                        acc.put("verified", verified)
                        acc.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                        root.put(key, acc)
                    }
                }
                writeRootUnlocked(root)
            }
        }
    }

    suspend fun applyIncomingRemoteMessage(
        payload: JSONObject,
        fallbackRecipientUserId: String = "",
        markReadIfContactId: String? = null
    ): String? = withContext(Dispatchers.IO) {
        val candidateRecipients = listOf(
            payload.optCleanString("recipientUserId"),
            payload.optCleanString("recipientUsername"),
            payload.optCleanString("to"),
            payload.optCleanString("target"),
            payload.optCleanString("recipient"),
            fallbackRecipientUserId.trim()
        ).filter { it.isNotBlank() }.distinct()
        val senderKey = payload.optCleanString("senderUserId")
            .ifBlank { payload.optCleanString("senderUsername") }
            .ifBlank { payload.optCleanString("from") }
            .ifBlank { payload.optCleanString("sender") }
        val senderHandle = payload.optCleanString("senderUsername")
            .ifBlank { payload.optCleanString("from") }
            .ifBlank { payload.optCleanString("sender") }
            .ifBlank { senderKey }
        val senderName = payload.optCleanString("senderDisplayName", senderHandle).ifBlank { senderHandle }
        val text = payload.optCleanString("text", "")
        val messageType = payload.optCleanString("messageType", "text").ifBlank { "text" }
        val mediaData = payload.optNullableCleanString("mediaData")
        val durationSec = payload.optLong("durationSec", 0L)
        val timeLabel = payload.optCleanString("timeLabel", currentFormattedTime()).ifBlank { currentFormattedTime() }
        val nowSec = payload.optLong("createdAtSec", System.currentTimeMillis() / 1000L)
        val senderMsgId = payload.optCleanString("senderMessageId").ifBlank { payload.optCleanString("messageId") }
        val senderContactId = payload.optCleanString("senderContactId").ifBlank { payload.optCleanString("contactId") }
        if (candidateRecipients.isEmpty() || senderHandle.isBlank() || (text.isBlank() && mediaData.isNullOrBlank())) {
            return@withContext null
        }

        mutex.withLock {
            val root = readRootUnlocked()
            val resolvedKey = candidateRecipients.firstNotNullOfOrNull {
                findAccountKeyByUsernameUnlocked(root, it)
            } ?: return@withLock null
            val recipientAcc = root.optJSONObject(resolvedKey) ?: return@withLock null
            if (senderMsgId.isNotBlank() && readDeletedMessageIdsSetUnlocked(recipientAcc).contains(senderMsgId)) {
                return@withLock null
            }
            val existingMsgs = recipientAcc.optJSONObject("messages")
            if (senderMsgId.isNotBlank() && existingMsgs != null) {
                val mKeys = existingMsgs.keys()
                while (mKeys.hasNext()) {
                    val cId = mKeys.next()
                    val arr = existingMsgs.optJSONArray(cId) ?: continue
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        if (m.optString("senderMessageId") == senderMsgId || m.optString("id") == senderMsgId) {
                            return@withLock resolveContactIdUnlocked(recipientAcc, cId)
                        }
                    }
                }
            }
            val deliveredContactId = deliverToLocalPeerUnlocked(
                root = root,
                peerKey = resolvedKey,
                peerAccount = recipientAcc,
                senderHandle = senderHandle,
                senderDisplayName = senderName,
                senderBio = payload.optCleanString("senderBio", ""),
                senderPhotoData = payload.optNullableCleanString("senderPhotoData"),
                senderBannerData = payload.optNullableCleanString("senderBannerData"),
                visibleToPeer = true,
                senderKey = senderKey.ifBlank { senderHandle },
                text = text,
                messageType = messageType,
                mediaData = mediaData,
                durationSec = durationSec,
                timeLabel = timeLabel,
                nowSec = nowSec,
                replyToText = payload.optNullableCleanString("replyToText"),
                replyToSender = payload.optNullableCleanString("replyToSender"),
                replyToMessageId = payload.optNullableCleanString("replyToMessageId"),
                senderMessageId = senderMsgId.takeIf { it.isNotBlank() },
                senderContactId = senderContactId.takeIf { it.isNotBlank() },
                markReadIfContactId = markReadIfContactId,
                isOneSeen = payload.optBoolean("isOneSeen", payload.optBoolean("oneSeen", false)),
                isOpened = payload.optBoolean("isOpened", payload.optBoolean("opened", false))
            ) ?: return@withLock null
            consolidateDuplicateChatThreadsUnlocked(root, resolvedKey, recipientAcc)
            val survivingContactId = resolveContactIdUnlocked(recipientAcc, deliveredContactId)
            root.put(resolvedKey, recipientAcc)
            writeRootUnlocked(
                root = root,
                notifyProfile = false,
                notifyContacts = true,
                notifyMessages = true,
                notifyStories = false
            )
            survivingContactId
        }
    }

    suspend fun markMessageOpened(
        usernameKey: String,
        contactId: String,
        messageId: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mutex.withLock {
                val root = readRootUnlocked()
                val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@runCatching
                val account = root.optJSONObject(accountKey) ?: return@runCatching
                val effectiveContactId = resolveContactIdUnlocked(account, contactId)
                val messagesObj = account.optJSONObject("messages") ?: return@runCatching

                var changed = false
                fun markInArray(arr: JSONArray?): Boolean {
                    if (arr == null) return false
                    var modified = false
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        if (m.optString("id") == messageId || m.optString("senderMessageId") == messageId) {
                            m.put("isOpened", true)
                            m.put("opened", true)
                            modified = true
                        }
                    }
                    return modified
                }

                if (markInArray(messagesObj.optJSONArray(effectiveContactId))) changed = true
                if (markInArray(messagesObj.optJSONArray(contactId))) changed = true

                // Also find peer contact to update peer account if local
                val contacts = account.optJSONArray("contacts") ?: JSONArray()
                var peerTarget = ""
                for (i in 0 until contacts.length()) {
                    val c = contacts.optJSONObject(i) ?: continue
                    if (c.optString("id") == effectiveContactId || c.optString("id") == contactId) {
                        peerTarget = c.optString("peerUid").ifBlank { c.optString("username") }
                        break
                    }
                }
                if (peerTarget.isNotBlank()) {
                    val peerKey = findAccountKeyByUsernameUnlocked(root, peerTarget)
                    if (peerKey != null && peerKey != accountKey) {
                        val peerAcc = root.optJSONObject(peerKey)
                        val peerMsgs = peerAcc?.optJSONObject("messages")
                        if (peerMsgs != null) {
                            val keys = peerMsgs.keys()
                            while (keys.hasNext()) {
                                val cId = keys.next()
                                if (markInArray(peerMsgs.optJSONArray(cId))) {
                                    root.put(peerKey, peerAcc)
                                    changed = true
                                }
                            }
                        }
                    }
                }

                if (changed) {
                    root.put(accountKey, account)
                    writeRootUnlocked(
                        root = root,
                        notifyProfile = false,
                        notifyContacts = false,
                        notifyMessages = true,
                        notifyStories = false
                    )
                }
            }
        }
    }

    suspend fun getMessageSnapshot(
        usernameKey: String,
        contactId: String,
        messageId: String
    ): ChatMessage? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val root = readRootUnlocked()
            val accountKey = findAccountKeyByUsernameUnlocked(root, usernameKey) ?: return@withLock null
            val account = root.optJSONObject(accountKey) ?: return@withLock null
            val effectiveContactId = resolveContactIdUnlocked(account, contactId)
            val messagesObj = account.optJSONObject("messages") ?: return@withLock null
            val candidates = listOf(effectiveContactId, contactId).distinct()
            for (cId in candidates) {
                val arr = messagesObj.optJSONArray(cId) ?: continue
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    if (m.optString("id") == messageId || m.optString("senderMessageId") == messageId) {
                        return@withLock jsonToChatMessage(m)
                    }
                }
            }
            null
        }
    }

    suspend fun applyRemoteMessageOpened(payload: JSONObject) = withContext(Dispatchers.IO) {
        val candidateMsgIds = listOf(
            payload.optCleanString("id"),
            payload.optCleanString("messageId"),
            payload.optCleanString("senderMessageId")
        ).filter { it.isNotBlank() }.distinct()
        if (candidateMsgIds.isEmpty()) return@withContext
        mutex.withLock {
            val root = readRootUnlocked()
            var anyChanged = false
            val accKeys = root.keys()
            while (accKeys.hasNext()) {
                val aKey = accKeys.next()
                val acc = root.optJSONObject(aKey) ?: continue
                val msgsObj = acc.optJSONObject("messages") ?: continue
                val cKeys = msgsObj.keys()
                var accModified = false
                while (cKeys.hasNext()) {
                    val cId = cKeys.next()
                    val arr = msgsObj.optJSONArray(cId) ?: continue
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        val localId = m.optString("id")
                        val senderMsgId = m.optString("senderMessageId")
                        if (localId in candidateMsgIds || senderMsgId in candidateMsgIds) {
                            m.put("isOpened", true)
                            m.put("opened", true)
                            accModified = true
                            anyChanged = true
                        }
                    }
                }
                if (accModified) {
                    root.put(aKey, acc)
                }
            }
            if (anyChanged) {
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = false,
                    notifyMessages = true,
                    notifyStories = false
                )
            }
        }
    }

    private fun receiptStatusRank(status: String): Int = when (status.lowercase()) {
        MessageReceiptStatus.READ.key -> 3
        MessageReceiptStatus.DELIVERED.key -> 2
        else -> 1
    }

    suspend fun applyRemoteReceiptUpdate(payload: JSONObject) = withContext(Dispatchers.IO) {
        val ownerCandidates = listOf(
            payload.optCleanString("userId"),
            payload.optCleanString("recipientUserId"),
            payload.optCleanString("recipientUsername"),
            payload.optCleanString("to"),
            payload.optCleanString("target")
        ).filter { it.isNotBlank() }.distinct()
        val contactId = payload.optCleanString("contactId")
        val msgId = payload.optCleanString("messageId")
        val readerHandle = NomiChatRepository.normalizeUsername(
            payload.optCleanString("readerUsername").ifBlank { payload.optCleanString("from") }
        )
        val status = payload.optCleanString("receiptStatus", MessageReceiptStatus.DELIVERED.key)
            .ifBlank { MessageReceiptStatus.DELIVERED.key }
        val newRank = receiptStatusRank(status)
        if (ownerCandidates.isEmpty() || (contactId.isBlank() && msgId.isBlank() && readerHandle.isBlank())) {
            return@withContext
        }
        mutex.withLock {
            val root = readRootUnlocked()
            val resolvedKey = ownerCandidates.firstNotNullOfOrNull {
                findAccountKeyByUsernameUnlocked(root, it)
            } ?: return@withLock
            val acc = root.optJSONObject(resolvedKey) ?: return@withLock
            var effectiveContactId = if (contactId.isNotBlank()) resolveContactIdUnlocked(acc, contactId) else ""
            val contacts = acc.optJSONArray("contacts")
            val msgsObj = acc.optJSONObject("messages")

            // If contactId came from the peer's side, resolve local contact by readerHandle or msgId
            val hasDirectThread = effectiveContactId.isNotBlank() && msgsObj?.has(effectiveContactId) == true
            if (!hasDirectThread && contacts != null) {
                if (readerHandle.isNotBlank()) {
                    for (i in 0 until contacts.length()) {
                        val c = contacts.optJSONObject(i) ?: continue
                        val cHandle = NomiChatRepository.normalizeUsername(c.optString("username", ""))
                        if (cHandle == readerHandle) {
                            effectiveContactId = c.optString("id")
                            break
                        }
                    }
                }
                if (effectiveContactId.isBlank() && msgId.isNotBlank() && msgsObj != null) {
                    val mKeys = msgsObj.keys()
                    while (mKeys.hasNext()) {
                        val cId = mKeys.next()
                        val arr = msgsObj.optJSONArray(cId) ?: continue
                        for (i in 0 until arr.length()) {
                            val m = arr.optJSONObject(i) ?: continue
                            if (m.optString("id") == msgId || m.optString("senderMessageId") == msgId) {
                                effectiveContactId = resolveContactIdUnlocked(acc, cId)
                                break
                            }
                        }
                        if (effectiveContactId.isNotBlank()) break
                    }
                }
            }
            if (effectiveContactId.isBlank()) return@withLock

            var changed = false
            val msgs = msgsObj?.optJSONArray(effectiveContactId)
            if (msgs != null) {
                for (i in 0 until msgs.length()) {
                    val m = msgs.optJSONObject(i) ?: continue
                    val matchesMsg = msgId.isBlank() ||
                        m.optString("id") == msgId ||
                        m.optString("senderMessageId") == msgId
                    if (matchesMsg) {
                        val currentRank = receiptStatusRank(m.optString("receiptStatus", MessageReceiptStatus.SENT.key))
                        if (newRank > currentRank) {
                            m.put("receiptStatus", status)
                            changed = true
                        }
                    }
                }
            }
            if (contacts != null) {
                for (i in 0 until contacts.length()) {
                    val c = contacts.optJSONObject(i) ?: continue
                    if (c.optString("id") == effectiveContactId) {
                        val currentRank = receiptStatusRank(
                            c.optString("lastMessageReceiptStatus", MessageReceiptStatus.SENT.key)
                        )
                        if (newRank > currentRank) {
                            c.put("lastMessageReceiptStatus", status)
                            changed = true
                        }
                    }
                }
            }
            if (changed) {
                root.put(resolvedKey, acc)
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = true,
                    notifyMessages = true,
                    notifyStories = false
                )
            }
        }
    }

    suspend fun applyRemoteProfileUpdate(payload: JSONObject) = withContext(Dispatchers.IO) {
        val targetId = payload.optCleanString("userId").ifBlank { payload.optCleanString("username") }
        if (targetId.isBlank()) return@withContext
        mutex.withLock {
            val root = readRootUnlocked()
            val resolvedKey = findAccountKeyByUsernameUnlocked(root, targetId)
            var profileModified = false
            var contactModified = false
            if (resolvedKey != null) {
                val acc = root.optJSONObject(resolvedKey) ?: return@withLock
                if (payload.has("displayName")) acc.put("displayName", payload.optCleanString("displayName"))
                if (payload.has("username")) acc.put("username", payload.optCleanString("username"))
                if (payload.has("bio")) acc.put("bio", payload.optCleanString("bio"))
                if (payload.has("dob")) acc.put("dob", payload.optCleanString("dob"))
                if (payload.has("photoData")) acc.put("photoData", payload.opt("photoData"))
                if (payload.has("bannerData")) acc.put("bannerData", payload.opt("bannerData"))
                if (payload.has("profileVisibility")) acc.put("profileVisibility", payload.optCleanString("profileVisibility"))
                if (payload.has("showOnlineStatus")) acc.put("showOnlineStatus", payload.optBoolean("showOnlineStatus", true))
                if (payload.has("online")) acc.put("online", payload.optBoolean("online", false))
                if (payload.has("verified")) acc.put("verified", payload.optBoolean("verified", false))
                if (payload.has("accountStatus")) acc.put("accountStatus", payload.optCleanString("accountStatus", "active"))
                if (payload.has("bannedByAdmin")) acc.put("bannedByAdmin", payload.optBoolean("bannedByAdmin", false))
                acc.put("updatedAtSec", payload.optLong("updatedAtSec", System.currentTimeMillis() / 1000L))
                root.put(resolvedKey, acc)
                profileModified = true
            }
            val peerHandle = payload.optCleanString("username", "")
            val allKeys = root.keys()
            while (allKeys.hasNext()) {
                val k = allKeys.next()
                val other = root.optJSONObject(k) ?: continue
                val contacts = other.optJSONArray("contacts") ?: continue
                var changed = false
                for (i in 0 until contacts.length()) {
                    val c = contacts.optJSONObject(i) ?: continue
                    if (c.optString("peerUid") == targetId ||
                        (peerHandle.isNotBlank() && c.optString("username").equals(peerHandle, ignoreCase = true))
                    ) {
                        if (payload.has("displayName") && !c.optBoolean("customRenamed", false)) {
                            c.put("name", payload.optCleanString("displayName"))
                        }
                        if (peerHandle.isNotBlank()) c.put("username", peerHandle)
                        if (payload.has("bio")) c.put("bio", payload.optCleanString("bio"))
                        if (payload.has("photoData")) c.put("photoData", payload.opt("photoData"))
                        if (payload.has("bannerData")) c.put("bannerData", payload.opt("bannerData"))
                        if (payload.has("online")) c.put("online", payload.optBoolean("online", false))
                        if (payload.has("accountStatus")) c.put("accountStatus", payload.optCleanString("accountStatus", "active"))
                        c.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                        changed = true
                    }
                }
                if (changed) {
                    root.put(k, other)
                    contactModified = true
                }
            }
            if (profileModified || contactModified) {
                writeRootUnlocked(
                    root = root,
                    notifyProfile = profileModified,
                    notifyContacts = contactModified || profileModified,
                    notifyMessages = false,
                    notifyStories = profileModified
                )
            }
        }
    }

    suspend fun applyRemoteContactAdd(
        activeUserId: String,
        payload: JSONObject
    ) = withContext(Dispatchers.IO) {
        val threadType = payload.optCleanString("threadType", "chat").ifBlank { "chat" }
        if (threadType != "chat") return@withContext

        val senderId = payload.optCleanString("senderUserId")
            .ifBlank { payload.optCleanString("userId") }
            .ifBlank { payload.optCleanString("from") }
        val senderHandle = NomiChatRepository.normalizeUsername(
            payload.optCleanString("senderUsername")
                .ifBlank { payload.optCleanString("from") }
        )
        val targetUid = payload.optCleanString("recipientUserId")
            .ifBlank { payload.optCleanString("peerUid") }
            .ifBlank { payload.optCleanString("to") }
            .ifBlank { payload.optCleanString("target") }
        val targetHandle = NomiChatRepository.normalizeUsername(
            payload.optCleanString("recipientUsername")
                .ifBlank { payload.optCleanString("username") }
                .ifBlank { payload.optCleanString("recipient") }
        )

        mutex.withLock {
            val root = readRootUnlocked()
            val ownerKey = findAccountKeyByUsernameUnlocked(root, activeUserId) ?: return@withLock
            val ownerAcc = root.optJSONObject(ownerKey) ?: return@withLock
            val ownerUid = ownerAcc.optString("userId", ownerKey).ifBlank { ownerKey }
            val ownerHandle = NomiChatRepository.normalizeUsername(ownerAcc.optString("username", ownerKey))

            val isSenderSelf = (senderId.isNotBlank() && (senderId == ownerKey || senderId == ownerUid)) ||
                (senderHandle.isNotBlank() && ownerHandle.isNotBlank() && senderHandle == ownerHandle)
            val isRecipientSelf = (targetUid.isNotBlank() && (targetUid == ownerKey || targetUid == ownerUid)) ||
                (targetHandle.isNotBlank() && ownerHandle.isNotBlank() && targetHandle == ownerHandle)

            val peerUid: String
            val peerHandle: String
            val peerName: String
            val peerBio: String
            val peerPhoto: String?

            when {
                isRecipientSelf && !isSenderSelf -> {
                    peerUid = senderId
                    peerHandle = senderHandle.ifBlank { NomiChatRepository.normalizeUsername(senderId) }
                    peerName = payload.optCleanString("senderDisplayName", peerHandle).ifBlank { peerHandle }
                    peerBio = payload.optCleanString("senderBio", "")
                    peerPhoto = payload.optNullableCleanString("senderPhotoData")
                }
                isSenderSelf && !isRecipientSelf -> {
                    peerUid = targetUid
                    peerHandle = targetHandle.ifBlank { NomiChatRepository.normalizeUsername(targetUid) }
                    peerName = payload.optCleanString("name", peerHandle).ifBlank { peerHandle }
                    peerBio = payload.optCleanString("peerBio", "")
                    peerPhoto = payload.optNullableCleanString("peerPhotoData")
                }
                else -> return@withLock
            }

            if (peerHandle.isBlank() && peerUid.isBlank()) return@withLock
            if ((peerUid.isNotBlank() && (peerUid == ownerKey || peerUid == ownerUid)) ||
                (peerHandle.isNotBlank() && peerHandle == ownerHandle)
            ) {
                return@withLock
            }

            val contacts = ownerAcc.optJSONArray("contacts") ?: JSONArray()
            val nowSec = System.currentTimeMillis() / 1000L
            var matchedIndex = -1
            for (i in 0 until contacts.length()) {
                val c = contacts.optJSONObject(i) ?: continue
                if (c.optString("threadType", "chat") != "chat") continue
                val cHandle = NomiChatRepository.normalizeUsername(c.optString("username", ""))
                val cPeer = c.optString("peerUid", "")
                if ((peerUid.isNotBlank() && cPeer == peerUid) ||
                    (peerHandle.isNotBlank() && cHandle == peerHandle)
                ) {
                    matchedIndex = i
                    break
                }
            }

            val contactId: String
            if (matchedIndex >= 0) {
                val existing = contacts.optJSONObject(matchedIndex) ?: return@withLock
                contactId = existing.optString("id")
                if (!existing.optBoolean("customRenamed", false) && peerName.isNotBlank()) {
                    existing.put("name", peerName.take(60))
                }
                if (peerHandle.isNotBlank()) existing.put("username", peerHandle)
                if (peerUid.isNotBlank()) existing.put("peerUid", peerUid)
                existing.put("isRegisteredPeer", true)
                if (peerBio.isNotBlank()) existing.put("bio", peerBio.take(200))
                if (!peerPhoto.isNullOrBlank()) existing.put("photoData", peerPhoto)
                existing.put("updatedAtSec", nowSec)
            } else {
                contactId = "c_${UUID.randomUUID().toString().take(8)}"
                val updatedContacts = JSONArray()
                updatedContacts.put(
                    JSONObject().apply {
                        put("id", contactId)
                        put("userId", ownerKey)
                        put("name", peerName.ifBlank { peerHandle }.take(60))
                        put("username", peerHandle)
                        put("phone", if (peerHandle.isNotBlank()) "@$peerHandle" else "")
                        put("threadType", "chat")
                        put("bio", peerBio.take(200))
                        if (!peerPhoto.isNullOrBlank()) put("photoData", peerPhoto) else put("photoData", JSONObject.NULL)
                        put("bannerData", JSONObject.NULL)
                        put("online", true)
                        put("typing", false)
                        put("unreadCount", 0L)
                        put("lastMessageText", "")
                        put("lastMessageFromMe", false)
                        put("lastMessageTimeLabel", "")
                        put("hasCallHistory", false)
                        put("lastCallDirection", "")
                        put("lastCallTimeLabel", "")
                        put("lastCallAtSec", 0L)
                        put("pinned", false)
                        put("locked", false)
                        put("blocked", false)
                        put("archived", false)
                        put("peerUid", peerUid)
                        put("isRegisteredPeer", true)
                        put("accountStatus", "active")
                        put("reportCount", 0L)
                        put("reportedBy", JSONArray())
                        put("createdAtSec", nowSec)
                        put("updatedAtSec", nowSec)
                    }
                )
                for (i in 0 until contacts.length()) {
                    contacts.optJSONObject(i)?.let { updatedContacts.put(it) }
                }
                ownerAcc.put("contacts", updatedContacts)
                val messagesObj = ownerAcc.optJSONObject("messages") ?: JSONObject()
                if (!messagesObj.has(contactId)) {
                    messagesObj.put(contactId, JSONArray())
                }
                ownerAcc.put("messages", messagesObj)
            }

            consolidateDuplicateChatThreadsUnlocked(root, ownerKey, ownerAcc)
            root.put(ownerKey, ownerAcc)
            writeRootUnlocked(
                root = root,
                notifyProfile = false,
                notifyContacts = true,
                notifyMessages = true,
                notifyStories = false
            )
        }
    }

    suspend fun applyRemoteTypingStatus(payload: JSONObject) = withContext(Dispatchers.IO) {
        val ownerCandidates = listOf(
            payload.optCleanString("userId"),
            payload.optCleanString("recipientUserId"),
            payload.optCleanString("recipientUsername"),
            payload.optCleanString("to"),
            payload.optCleanString("target")
        ).filter { it.isNotBlank() }.distinct()
        val contactId = payload.optCleanString("contactId")
        val senderId = payload.optCleanString("senderUserId").ifBlank { payload.optCleanString("from") }
        val senderHandle = payload.optCleanString("senderUsername")
            .ifBlank { payload.optCleanString("from") }
            .trim()
            .removePrefix("@")
        val typing = payload.optBoolean("typing", false)
        if (ownerCandidates.isEmpty()) return@withContext
        mutex.withLock {
            val root = readRootUnlocked()
            val resolvedKey = ownerCandidates.firstNotNullOfOrNull {
                findAccountKeyByUsernameUnlocked(root, it)
            } ?: return@withLock
            val acc = root.optJSONObject(resolvedKey) ?: return@withLock
            val resolvedCid = if (contactId.isNotBlank()) resolveContactIdUnlocked(acc, contactId) else ""
            val contacts = acc.optJSONArray("contacts") ?: return@withLock
            for (i in 0 until contacts.length()) {
                val c = contacts.optJSONObject(i) ?: continue
                val matchesByPeer = (senderId.isNotBlank() && c.optString("peerUid") == senderId) ||
                    (senderHandle.isNotBlank() && c.optString("username").equals(senderHandle, ignoreCase = true))
                val matchesById = resolvedCid.isNotBlank() && c.optString("id") == resolvedCid
                if (matchesByPeer || matchesById) {
                    if (c.optBoolean("typing", false) != typing) {
                        c.put("typing", typing)
                        root.put(resolvedKey, acc)
                        writeRootUnlocked(
                            root = root,
                            notifyProfile = false,
                            notifyContacts = true,
                            notifyMessages = false,
                            notifyStories = false
                        )
                    }
                    return@withLock
                }
            }
        }
    }

    suspend fun applyRemoteFullSyncSnapshot(userKey: String, payload: JSONObject) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val root = readRootUnlocked()
            val resolvedKey = findAccountKeyByUsernameUnlocked(root, userKey) ?: userKey
            val current = root.optJSONObject(resolvedKey) ?: JSONObject().apply {
                put("userId", userKey)
                put("username", payload.optString("username", userKey))
            }
            val deletedContacts = HashSet<String>().apply {
                val arr = current.optJSONArray("deletedIds")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }
            val deletedMsgs = readDeletedMessageIdsSetUnlocked(current)

            var hasProfileChange = false
            payload.optJSONObject("profile")?.let { prof ->
                val keys = prof.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k != "contacts" && k != "messages" && k != "deletedIds" && k != "deletedMessageIds") {
                        current.put(k, prof.opt(k))
                        hasProfileChange = true
                    }
                }
            }

            var hasContactChange = false
            payload.optJSONArray("contacts")?.let { remoteContacts ->
                val localContacts = current.optJSONArray("contacts") ?: JSONArray()
                val merged = LinkedHashMap<String, JSONObject>()
                for (i in 0 until localContacts.length()) {
                    localContacts.optJSONObject(i)?.let { c ->
                        val cid = c.optString("id")
                        if (cid.isNotBlank() && !deletedContacts.contains(cid)) {
                            merged[cid] = c
                        }
                    }
                }
                for (i in 0 until remoteContacts.length()) {
                    remoteContacts.optJSONObject(i)?.let { rc ->
                        val rawCid = rc.optString("id")
                        if (rawCid.isNotBlank() && !deletedContacts.contains(rawCid)) {
                            val targetCid = resolveContactIdUnlocked(current, rawCid)
                            if (!deletedContacts.contains(targetCid)) {
                                val existingLocal = merged[targetCid]
                                if (existingLocal == null) {
                                    val clone = JSONObject(rc.toString()).apply {
                                        put("id", targetCid)
                                    }
                                    merged[targetCid] = clone
                                    hasContactChange = true
                                } else {
                                    val localUpdated = existingLocal.optLong("updatedAtSec", 0L)
                                    val remoteUpdated = rc.optLong("updatedAtSec", 0L)
                                    if (remoteUpdated > localUpdated) {
                                        val preservedCustom = existingLocal.optBoolean("customRenamed", false)
                                        val preservedName = existingLocal.optString("name", "")
                                        val clone = JSONObject(rc.toString()).apply {
                                            put("id", targetCid)
                                            if (preservedCustom && preservedName.isNotBlank()) {
                                                put("name", preservedName)
                                                put("customRenamed", true)
                                            }
                                        }
                                        merged[targetCid] = clone
                                        hasContactChange = true
                                    }
                                }
                            }
                        }
                    }
                }
                current.put("contacts", JSONArray(merged.values.toList()))
            }

            var hasMessageChange = false
            val touchedContactIds = LinkedHashSet<String>()
            payload.optJSONObject("messages")?.let { remoteMsgs ->
                val localMsgs = current.optJSONObject("messages") ?: JSONObject()
                val cKeys = remoteMsgs.keys()
                while (cKeys.hasNext()) {
                    val rawCid = cKeys.next()
                    if (deletedContacts.contains(rawCid)) continue
                    val cid = resolveContactIdUnlocked(current, rawCid)
                    if (deletedContacts.contains(cid)) continue

                    val rArr = remoteMsgs.optJSONArray(rawCid) ?: continue
                    val lArr = localMsgs.optJSONArray(cid) ?: JSONArray()

                    val byDedupeKey = LinkedHashMap<String, JSONObject>()
                    val idToKey = HashMap<String, String>()
                    val senderIdToKey = HashMap<String, String>()

                    fun indexEntry(key: String, msgObj: JSONObject) {
                        byDedupeKey[key] = msgObj
                        val mId = msgObj.optCleanString("id")
                        val sId = msgObj.optCleanString("senderMessageId")
                        if (mId.isNotBlank()) idToKey[mId] = key
                        if (sId.isNotBlank()) senderIdToKey[sId] = key
                    }

                    for (i in 0 until lArr.length()) {
                        val lm = lArr.optJSONObject(i) ?: continue
                        val sId = lm.optCleanString("senderMessageId")
                        val mId = lm.optCleanString("id").ifBlank {
                            sId.ifBlank { "m_${lm.optLong("createdAtSec", 0L)}_${lm.optString("sender")}_${lm.optString("text").hashCode()}" }
                        }
                        if (deletedMsgs.contains(mId) || (sId.isNotBlank() && deletedMsgs.contains(sId))) continue
                        lm.put("id", mId)
                        lm.put("contactId", cid)
                        val key = if (sId.isNotBlank()) "s:$sId" else "id:$mId"
                        indexEntry(key, lm)
                    }

                    for (i in 0 until rArr.length()) {
                        val rm = rArr.optJSONObject(i) ?: continue
                        val rsId = rm.optCleanString("senderMessageId")
                        val rmId = rm.optCleanString("id").ifBlank {
                            rsId.ifBlank { "m_${rm.optLong("createdAtSec", 0L)}_${rm.optString("sender")}_${rm.optString("text").hashCode()}" }
                        }
                        if (deletedMsgs.contains(rmId) || (rsId.isNotBlank() && deletedMsgs.contains(rsId))) continue

                        val matchedKey = idToKey[rmId]
                            ?: rsId.takeIf { it.isNotBlank() }?.let { senderIdToKey[it] ?: idToKey[it] }
                            ?: rmId.takeIf { it.isNotBlank() }?.let { senderIdToKey[it] }

                        if (matchedKey != null) {
                            val existing = byDedupeKey[matchedKey]
                            if (existing != null) {
                                val remoteStatus = rm.optCleanString("receiptStatus", MessageReceiptStatus.SENT.key)
                                val localStatus = existing.optCleanString("receiptStatus", MessageReceiptStatus.SENT.key)
                                if (receiptStatusRank(remoteStatus) > receiptStatusRank(localStatus)) {
                                    existing.put("receiptStatus", remoteStatus)
                                    hasMessageChange = true
                                }
                            }
                        } else {
                            val clone = JSONObject(rm.toString()).apply {
                                put("id", rmId)
                                put("contactId", cid)
                            }
                            val key = if (rsId.isNotBlank()) "s:$rsId" else "id:$rmId"
                            indexEntry(key, clone)
                            hasMessageChange = true
                        }
                    }

                    val sorted = byDedupeKey.values.sortedBy { it.optLong("createdAtSec", 0L) }
                    localMsgs.put(cid, JSONArray(sorted))
                    touchedContactIds.add(cid)
                }
                current.put("messages", localMsgs)
            }

            var hasStoryChange = false
            payload.optJSONArray("stories")?.let { remoteStories ->
                val localStories = current.optJSONArray("stories") ?: JSONArray()
                val byId = LinkedHashMap<String, JSONObject>()
                val nowMs = System.currentTimeMillis()
                for (i in 0 until localStories.length()) {
                    val s = localStories.optJSONObject(i) ?: continue
                    val sid = s.optString("id")
                    if (sid.isNotBlank() && s.optLong("expiresAtMs", 0L) > nowMs) {
                        byId[sid] = s
                    }
                }
                for (i in 0 until remoteStories.length()) {
                    val rs = remoteStories.optJSONObject(i) ?: continue
                    val sid = rs.optString("id").ifBlank { rs.optString("storyId") }
                    if (sid.isBlank()) continue
                    val exp = rs.optLong("expiresAtMs", rs.optLong("createdAtMs", nowMs) + STORY_DURATION_MS)
                    if (exp <= nowMs) continue
                    val existing = byId[sid]
                    if (existing == null) {
                        val clone = JSONObject(rs.toString()).apply {
                            put("id", sid)
                            put("expiresAtMs", exp)
                        }
                        byId[sid] = clone
                        hasStoryChange = true
                    }
                }
                if (hasStoryChange) {
                    current.put("stories", JSONArray(byId.values.sortedByDescending { it.optLong("createdAtMs", 0L) }))
                }
            }

            if (consolidateDuplicateChatThreadsUnlocked(root, resolvedKey, current)) {
                hasContactChange = true
                hasMessageChange = true
            }
            for (cid in touchedContactIds) {
                val resolved = resolveContactIdUnlocked(current, cid)
                refreshContactPreviewFromMessagesUnlocked(current, resolved)
            }
            root.put(resolvedKey, current)
            writeRootUnlocked(
                root = root,
                notifyProfile = hasProfileChange,
                notifyContacts = hasContactChange || touchedContactIds.isNotEmpty(),
                notifyMessages = hasMessageChange || touchedContactIds.isNotEmpty(),
                notifyStories = hasStoryChange
            )
        }
    }

    suspend fun applyRemoteStoryView(payload: JSONObject) = withContext(Dispatchers.IO) {
        val storyId = payload.optString("storyId", "")
        val viewerUid = payload.optString("viewerUid", "")
            .ifBlank { payload.optString("userId", "") }
            .ifBlank { payload.optString("senderUserId", "") }
            .ifBlank { payload.optString("from", "") }
            .ifBlank { payload.optString("sender", "") }
        val viewerUsername = payload.optString("viewerUsername", viewerUid).ifBlank { viewerUid }
        val viewerName = payload.optString("viewerName", viewerUsername).ifBlank { viewerUsername }
        val viewerPhoto = if (payload.isNull("viewerPhotoData")) null else payload.optString("viewerPhotoData").takeIf { it.isNotBlank() }
        val viewedAtMs = payload.optLong("viewedAtMs", System.currentTimeMillis())

        if (storyId.isBlank() || viewerUid.isBlank()) return@withContext

        mutex.withLock {
            val root = readRootUnlocked()
            var anyModified = false
            val keys = root.keys()
            while (keys.hasNext()) {
                val accKey = keys.next()
                val acc = root.optJSONObject(accKey) ?: continue
                val storiesArr = acc.optJSONArray("stories") ?: continue
                var accModified = false
                for (i in 0 until storiesArr.length()) {
                    val sObj = storiesArr.optJSONObject(i) ?: continue
                    if (sObj.optString("id") == storyId) {
                        val ownerUid = acc.optString("userId", accKey)
                        val ownerHandle = acc.optString("username", "")
                        if (accKey == viewerUid ||
                            ownerUid == viewerUid ||
                            (ownerHandle.isNotBlank() && ownerHandle.equals(viewerUsername, ignoreCase = true))
                        ) {
                            continue
                        }
                        val viewedArr = sObj.optJSONArray("viewedByUids") ?: JSONArray()
                        var alreadyInViewed = false
                        for (j in 0 until viewedArr.length()) {
                            val v = viewedArr.optString(j)
                            if (v == viewerUid || v.equals(viewerUsername, ignoreCase = true)) {
                                alreadyInViewed = true
                                break
                            }
                        }
                        if (!alreadyInViewed) {
                            viewedArr.put(viewerUid)
                            sObj.put("viewedByUids", viewedArr)
                            accModified = true
                        }

                        val viewsArr = sObj.optJSONArray("views") ?: JSONArray()
                        var existingViewObj: JSONObject? = null
                        for (v in 0 until viewsArr.length()) {
                            val vObj = viewsArr.optJSONObject(v) ?: continue
                            val vUid = vObj.optString("viewerUid")
                            val vUser = vObj.optString("viewerUsername")
                            if (vUid == viewerUid || (viewerUsername.isNotBlank() && vUser.equals(viewerUsername, ignoreCase = true))) {
                                existingViewObj = vObj
                                break
                            }
                        }
                        if (existingViewObj == null) {
                            viewsArr.put(
                                JSONObject().apply {
                                    put("viewerUid", viewerUid)
                                    put("viewerName", viewerName)
                                    put("viewerUsername", viewerUsername)
                                    if (viewerPhoto != null) put("viewerPhotoData", viewerPhoto) else put("viewerPhotoData", JSONObject.NULL)
                                    put("liked", payload.optBoolean("liked", false))
                                    put("reactionEmoji", payload.optString("reactionEmoji", ""))
                                    put("viewedAtMs", viewedAtMs)
                                }
                            )
                            sObj.put("views", viewsArr)
                            accModified = true
                        } else if (viewerPhoto != null && existingViewObj.isNull("viewerPhotoData")) {
                            existingViewObj.put("viewerPhotoData", viewerPhoto)
                            accModified = true
                        }
                    }
                }
                if (accModified) {
                    acc.put("stories", storiesArr)
                    root.put(accKey, acc)
                    anyModified = true
                }
            }
            if (anyModified) {
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = false,
                    notifyMessages = false,
                    notifyStories = true
                )
            }
        }
    }

    suspend fun applyRemoteStoryReaction(payload: JSONObject) = withContext(Dispatchers.IO) {
        val storyId = payload.optString("storyId", "")
        val viewerUid = payload.optString("viewerUid", "")
            .ifBlank { payload.optString("userId", "") }
            .ifBlank { payload.optString("senderUserId", "") }
        val viewerUsername = payload.optString("viewerUsername", viewerUid).ifBlank { viewerUid }
        val viewerName = payload.optString("viewerName", viewerUsername).ifBlank { viewerUsername }
        val liked = if (payload.has("liked")) payload.optBoolean("liked") else null
        val reactionEmoji = if (payload.has("reactionEmoji")) payload.optString("reactionEmoji") else null
        if (storyId.isBlank() || viewerUid.isBlank()) return@withContext

        mutex.withLock {
            val root = readRootUnlocked()
            var anyModified = false
            val keys = root.keys()
            while (keys.hasNext()) {
                val accKey = keys.next()
                val acc = root.optJSONObject(accKey) ?: continue
                val storiesArr = acc.optJSONArray("stories") ?: continue
                var accModified = false
                for (i in 0 until storiesArr.length()) {
                    val sObj = storiesArr.optJSONObject(i) ?: continue
                    if (sObj.optString("id") == storyId) {
                        val likedArr = sObj.optJSONArray("likedByUids") ?: JSONArray()
                        if (liked != null) {
                            val newLikedArr = JSONArray()
                            for (j in 0 until likedArr.length()) {
                                val item = likedArr.optString(j)
                                if (item != viewerUid) newLikedArr.put(item)
                            }
                            if (liked) newLikedArr.put(viewerUid)
                            sObj.put("likedByUids", newLikedArr)
                            accModified = true
                        }
                        val viewsArr = sObj.optJSONArray("views") ?: JSONArray()
                        var matchedView: JSONObject? = null
                        for (v in 0 until viewsArr.length()) {
                            val vObj = viewsArr.optJSONObject(v) ?: continue
                            val vUid = vObj.optString("viewerUid")
                            val vUser = vObj.optString("viewerUsername")
                            if (vUid == viewerUid || (viewerUsername.isNotBlank() && vUser.equals(viewerUsername, ignoreCase = true))) {
                                matchedView = vObj
                                break
                            }
                        }
                        if (matchedView != null) {
                            if (liked != null) matchedView.put("liked", liked)
                            if (reactionEmoji != null) matchedView.put("reactionEmoji", reactionEmoji)
                            accModified = true
                        } else {
                            viewsArr.put(
                                JSONObject().apply {
                                    put("viewerUid", viewerUid)
                                    put("viewerName", viewerName)
                                    put("viewerUsername", viewerUsername)
                                    put("viewerPhotoData", JSONObject.NULL)
                                    put("liked", liked ?: false)
                                    put("reactionEmoji", reactionEmoji.orEmpty())
                                    put("viewedAtMs", System.currentTimeMillis())
                                }
                            )
                            sObj.put("views", viewsArr)
                            accModified = true
                        }
                    }
                }
                if (accModified) {
                    acc.put("stories", storiesArr)
                    root.put(accKey, acc)
                    anyModified = true
                }
            }
            if (anyModified) {
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = false,
                    notifyMessages = false,
                    notifyStories = true
                )
            }
        }
    }

    suspend fun applyRemoteStoryPost(payload: JSONObject) = withContext(Dispatchers.IO) {
        val storyId = payload.optString("storyId", "").ifBlank { payload.optString("id", "") }
        val authorUid = payload.optString("userId", "").ifBlank { payload.optString("authorUid", "") }
        val authorUsername = payload.optString("authorUsername", "").ifBlank { payload.optString("username", authorUid) }
        val authorName = payload.optString("authorName", "").ifBlank { payload.optString("displayName", authorUsername) }
        val authorPhoto = if (payload.isNull("authorPhotoData")) null else payload.optString("authorPhotoData").takeIf { it.isNotBlank() }
        val mediaData = payload.optString("mediaData", "")
        if (storyId.isBlank() || authorUid.isBlank() || mediaData.isBlank()) return@withContext

        val nowMs = System.currentTimeMillis()
        val createdAtMs = payload.optLong("createdAtMs", nowMs)
        val expiresAtMs = payload.optLong("expiresAtMs", createdAtMs + STORY_DURATION_MS)
        if (expiresAtMs <= nowMs) return@withContext

        mutex.withLock {
            val root = readRootUnlocked()
            val resolvedKey = findAccountKeyByUsernameUnlocked(root, authorUid)
                ?: findAccountKeyByUsernameUnlocked(root, authorUsername)
                ?: authorUid
            val acc = root.optJSONObject(resolvedKey) ?: JSONObject().apply {
                put("userId", authorUid)
                put("username", authorUsername)
                put("displayName", authorName)
                if (authorPhoto != null) put("photoData", authorPhoto)
            }
            val storiesArr = acc.optJSONArray("stories") ?: JSONArray()
            val keptStories = JSONArray()
            var existingObj: JSONObject? = null
            for (i in 0 until storiesArr.length()) {
                val s = storiesArr.optJSONObject(i) ?: continue
                if (s.optString("id") == storyId) {
                    existingObj = s
                } else if (s.optLong("expiresAtMs", 0L) > nowMs) {
                    keptStories.put(s)
                }
            }
            val storyObj = existingObj ?: JSONObject()
            storyObj.put("id", storyId)
            storyObj.put("userId", authorUid)
            storyObj.put("authorName", authorName)
            storyObj.put("authorUsername", authorUsername)
            if (authorPhoto != null) storyObj.put("authorPhotoData", authorPhoto)
            storyObj.put("mediaData", mediaData)
            storyObj.put("mediaType", payload.optString("mediaType", "image"))
            storyObj.put("caption", payload.optString("caption", ""))
            storyObj.put("storyFont", payload.optString("storyFont", StoryFontStyle.NOTO_NASTALIQ.key))
            storyObj.put("musicTag", payload.optString("musicTag", ""))
            storyObj.put("overlayText", payload.optString("overlayText", ""))
            storyObj.put("overlayColorHex", payload.optLong("overlayColorHex", 0xFFFFFFFFL))
            storyObj.put("overlayYFraction", payload.optDouble("overlayYFraction", 0.5))
            storyObj.put("overlayXFraction", payload.optDouble("overlayXFraction", 0.5))
            storyObj.put("stickersJson", payload.optString("stickersJson", ""))
            storyObj.put("drawingJson", payload.optString("drawingJson", ""))
            storyObj.put("cropMode", payload.optString("cropMode", "crop"))
            storyObj.put("rotationDegrees", payload.optLong("rotationDegrees", 0L))
            if (!storyObj.has("viewedByUids")) storyObj.put("viewedByUids", JSONArray())
            if (!storyObj.has("likedByUids")) storyObj.put("likedByUids", JSONArray())
            if (!storyObj.has("views")) storyObj.put("views", JSONArray())
            storyObj.put("createdAtMs", createdAtMs)
            storyObj.put("expiresAtMs", expiresAtMs)

            val updatedStories = JSONArray()
            updatedStories.put(storyObj)
            for (i in 0 until keptStories.length()) {
                updatedStories.put(keptStories.getJSONObject(i))
            }
            acc.put("stories", updatedStories)
            root.put(resolvedKey, acc)
            writeRootUnlocked(
                root = root,
                notifyProfile = false,
                notifyContacts = false,
                notifyMessages = false,
                notifyStories = true
            )
        }
    }

    suspend fun applyRemoteStoryDelete(payload: JSONObject) = withContext(Dispatchers.IO) {
        val storyId = payload.optString("storyId", "").ifBlank { payload.optString("id", "") }
        if (storyId.isBlank()) return@withContext

        mutex.withLock {
            val root = readRootUnlocked()
            var anyChanged = false
            val keys = root.keys()
            while (keys.hasNext()) {
                val accKey = keys.next()
                val acc = root.optJSONObject(accKey) ?: continue
                val storiesArr = acc.optJSONArray("stories") ?: continue
                val kept = JSONArray()
                var accChanged = false
                for (i in 0 until storiesArr.length()) {
                    val item = storiesArr.optJSONObject(i) ?: continue
                    if (item.optString("id") == storyId) {
                        accChanged = true
                    } else {
                        kept.put(item)
                    }
                }
                if (accChanged) {
                    acc.put("stories", kept)
                    root.put(accKey, acc)
                    anyChanged = true
                }
            }
            if (anyChanged) {
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = false,
                    notifyMessages = false,
                    notifyStories = true
                )
            }
        }
    }

    suspend fun applyRemoteMessageDelete(payload: JSONObject) = withContext(Dispatchers.IO) {
        val targetIds = linkedSetOf<String>().apply {
            payload.optCleanString("messageId").takeIf { it.isNotBlank() }?.let { add(it) }
            payload.optCleanString("senderMessageId").takeIf { it.isNotBlank() }?.let { add(it) }
            payload.optCleanString("id").takeIf { it.isNotBlank() }?.let { add(it) }
            val batchArr = payload.optJSONArray("messageIds") ?: payload.optJSONArray("ids")
            if (batchArr != null) {
                for (i in 0 until batchArr.length()) {
                    val id = batchArr.optString(i).trim()
                    if (id.isNotBlank() && !id.equals("null", ignoreCase = true)) {
                        add(id)
                    }
                }
            }
        }
        if (targetIds.isEmpty()) return@withContext

        val candidateAccountHints = listOf(
            payload.optCleanString("userId"),
            payload.optCleanString("recipientUserId"),
            payload.optCleanString("recipientUsername"),
            payload.optCleanString("to"),
            payload.optCleanString("target"),
            payload.optCleanString("senderUserId"),
            payload.optCleanString("senderUsername"),
            payload.optCleanString("from")
        ).filter { it.isNotBlank() }.distinct()

        mutex.withLock {
            val root = readRootUnlocked()
            val explicitTargetKeys = candidateAccountHints.mapNotNull {
                findAccountKeyByUsernameUnlocked(root, it)
            }.toSet()
            var anyModified = false
            val keys = root.keys()
            while (keys.hasNext()) {
                val accKey = keys.next()
                val acc = root.optJSONObject(accKey) ?: continue
                var accModified = false
                val allIdsToRecord = linkedSetOf<String>().apply { addAll(targetIds) }
                val msgsObj = acc.optJSONObject("messages")
                if (msgsObj != null) {
                    val mKeys = msgsObj.keys()
                    val modifiedCids = mutableListOf<String>()
                    while (mKeys.hasNext()) {
                        val cId = mKeys.next()
                        val mArr = msgsObj.optJSONArray(cId) ?: continue
                        val newArr = JSONArray()
                        var changedInThread = false
                        for (i in 0 until mArr.length()) {
                            val m = mArr.optJSONObject(i) ?: continue
                            val mId = m.optString("id")
                            val sId = m.optString("senderMessageId")
                            if (targetIds.contains(mId) || (sId.isNotBlank() && targetIds.contains(sId))) {
                                changedInThread = true
                                accModified = true
                                anyModified = true
                                if (mId.isNotBlank()) allIdsToRecord.add(mId)
                                if (sId.isNotBlank()) allIdsToRecord.add(sId)
                            } else {
                                newArr.put(m)
                            }
                        }
                        if (changedInThread) {
                            msgsObj.put(cId, newArr)
                            modifiedCids.add(cId)
                        }
                    }
                    for (cId in modifiedCids) {
                        refreshContactPreviewFromMessagesUnlocked(acc, cId)
                    }
                }
                if (accModified || explicitTargetKeys.contains(accKey)) {
                    val prevDelSize = acc.optJSONArray("deletedMessageIds")?.length() ?: 0
                    recordDeletedMessageIdsUnlocked(acc, allIdsToRecord)
                    val newDelSize = acc.optJSONArray("deletedMessageIds")?.length() ?: 0
                    if (newDelSize != prevDelSize) {
                        anyModified = true
                    }
                    if (accModified && msgsObj != null) {
                        acc.put("messages", msgsObj)
                    }
                    if (accModified || newDelSize != prevDelSize) {
                        root.put(accKey, acc)
                    }
                }
            }
            if (anyModified) {
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = true,
                    notifyMessages = true,
                    notifyStories = false
                )
            }
        }
    }

    suspend fun applyRemoteChatClear(payload: JSONObject) = withContext(Dispatchers.IO) {
        val ownerCandidates = listOf(
            payload.optCleanString("userId"),
            payload.optCleanString("recipientUserId"),
            payload.optCleanString("recipientUsername"),
            payload.optCleanString("to"),
            payload.optCleanString("target")
        ).filter { it.isNotBlank() }.distinct()
        val contactId = payload.optCleanString("contactId")
        if (ownerCandidates.isEmpty() || contactId.isBlank()) return@withContext

        mutex.withLock {
            val root = readRootUnlocked()
            val resolvedKey = ownerCandidates.firstNotNullOfOrNull {
                findAccountKeyByUsernameUnlocked(root, it)
            } ?: return@withLock
            val acc = root.optJSONObject(resolvedKey) ?: return@withLock
            val effectiveCid = resolveContactIdUnlocked(acc, contactId)
            val messagesObj = acc.optJSONObject("messages") ?: JSONObject()
            val clearedIds = mutableListOf<String>()
            for (cidKey in listOf(effectiveCid, contactId).distinct()) {
                val arr = messagesObj.optJSONArray(cidKey) ?: continue
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    m.optCleanString("id").takeIf { it.isNotBlank() }?.let { clearedIds.add(it) }
                    m.optCleanString("senderMessageId").takeIf { it.isNotBlank() }?.let { clearedIds.add(it) }
                }
                messagesObj.put(cidKey, JSONArray())
            }
            recordDeletedMessageIdsUnlocked(acc, clearedIds)
            val contacts = acc.optJSONArray("contacts")
            if (contacts != null) {
                for (i in 0 until contacts.length()) {
                    val obj = contacts.optJSONObject(i) ?: continue
                    if (obj.optString("id") == effectiveCid) {
                        obj.put("lastMessageText", "")
                        obj.put("lastMessageFromMe", false)
                        obj.put("lastMessageTimeLabel", "")
                        obj.put("lastMessageReceiptStatus", MessageReceiptStatus.SENT.key)
                        obj.put("lastMessageId", "")
                        obj.put("unreadCount", 0L)
                        obj.put("updatedAtSec", System.currentTimeMillis() / 1000L)
                        break
                    }
                }
            }
            acc.put("messages", messagesObj)
            root.put(resolvedKey, acc)
            writeRootUnlocked(
                root = root,
                notifyProfile = false,
                notifyContacts = true,
                notifyMessages = true,
                notifyStories = false
            )
        }
    }

    suspend fun applyRemoteChatDelete(payload: JSONObject) = withContext(Dispatchers.IO) {
        val ownerCandidates = listOf(
            payload.optCleanString("userId"),
            payload.optCleanString("recipientUserId"),
            payload.optCleanString("recipientUsername"),
            payload.optCleanString("to"),
            payload.optCleanString("target")
        ).filter { it.isNotBlank() }.distinct()
        val contactId = payload.optCleanString("contactId")
        if (ownerCandidates.isEmpty() || contactId.isBlank()) return@withContext

        mutex.withLock {
            val root = readRootUnlocked()
            val resolvedKey = ownerCandidates.firstNotNullOfOrNull {
                findAccountKeyByUsernameUnlocked(root, it)
            } ?: return@withLock
            val acc = root.optJSONObject(resolvedKey) ?: return@withLock
            val effectiveCid = resolveContactIdUnlocked(acc, contactId)

            val contacts = acc.optJSONArray("contacts") ?: JSONArray()
            val filtered = JSONArray()
            for (i in 0 until contacts.length()) {
                val c = contacts.optJSONObject(i) ?: continue
                val id = c.optString("id")
                if (id != effectiveCid && id != contactId) {
                    filtered.put(c)
                }
            }
            acc.put("contacts", filtered)

            val messagesObj = acc.optJSONObject("messages")
            if (messagesObj != null) {
                val clearedIds = mutableListOf<String>()
                for (cidKey in listOf(effectiveCid, contactId).distinct()) {
                    val arr = messagesObj.optJSONArray(cidKey) ?: continue
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        m.optCleanString("id").takeIf { it.isNotBlank() }?.let { clearedIds.add(it) }
                        m.optCleanString("senderMessageId").takeIf { it.isNotBlank() }?.let { clearedIds.add(it) }
                    }
                    messagesObj.remove(cidKey)
                }
                recordDeletedMessageIdsUnlocked(acc, clearedIds)
            }

            val deletedArr = acc.optJSONArray("deletedIds") ?: JSONArray()
            val deletedSet = HashSet<String>(deletedArr.length())
            for (i in 0 until deletedArr.length()) {
                deletedArr.optString(i).takeIf { it.isNotBlank() }?.let { deletedSet.add(it) }
            }
            for (idToRecord in listOf(effectiveCid, contactId).distinct()) {
                if (idToRecord.isNotBlank() && !deletedSet.contains(idToRecord)) {
                    deletedArr.put(idToRecord)
                    deletedSet.add(idToRecord)
                }
            }
            acc.put("deletedIds", deletedArr)

            root.put(resolvedKey, acc)
            writeRootUnlocked(
                root = root,
                notifyProfile = false,
                notifyContacts = true,
                notifyMessages = true,
                notifyStories = false
            )
        }
    }

    private fun jsonToModerationAlert(obj: JSONObject): ModerationAlert {
        val createdMs = obj.optLong("createdAtMs", 0L)
        return ModerationAlert(
            id = obj.optString("id", ""),
            alertType = obj.optString("alertType", "report"),
            reportedUid = obj.optString("reportedUid", ""),
            reportedUsername = obj.optString("reportedUsername", ""),
            reportedDisplayName = obj.optString("reportedDisplayName", ""),
            reporterUid = obj.optString("reporterUid", ""),
            reporterUsername = obj.optString("reporterUsername", ""),
            reason = obj.optString("reason", ""),
            appealMessage = obj.optString("appealMessage", ""),
            aiRecommendation = obj.optString("aiRecommendation", ""),
            aiRiskLevel = obj.optString("aiRiskLevel", ""),
            aiAnalysis = obj.optString("aiAnalysis", ""),
            aiPrompt = obj.optString("aiPrompt", ""),
            status = obj.optString("status", "pending"),
            adminEmail = obj.optString("adminEmail", ""),
            createdAtMs = createdMs,
            resolvedAtMs = obj.optLong("resolvedAtMs", 0L),
            createdAt = CloudTimestamp(createdMs / 1000L, 0),
            updatedAt = CloudTimestamp((obj.optLong("resolvedAtMs", createdMs)) / 1000L, 0)
        )
    }

    private fun currentFormattedTime(): String {
        return SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
    }

    private fun formatVoiceDuration(durationSec: Long): String {
        val sec = durationSec.coerceAtLeast(0L)
        return String.format(Locale.US, "%d:%02d", sec / 60L, sec % 60L)
    }

    suspend fun getLastIncomingMessageSnapshot(userKey: String, contactId: String): ChatMessage? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val root = readRootUnlocked()
            val key = findAccountKeyByUsernameUnlocked(root, userKey) ?: return@withLock null
            val acc = root.optJSONObject(key) ?: return@withLock null
            val effectiveContactId = resolveContactIdUnlocked(acc, contactId)
            val arr = acc.optJSONObject("messages")?.optJSONArray(effectiveContactId) ?: return@withLock null
            for (i in arr.length() - 1 downTo 0) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("sender") == "them") {
                    return@withLock jsonToChatMessage(obj)
                }
            }
            null
        }
    }

    fun observeProfileViews(userKey: String): Flow<List<ProfileChatViewRecord>> =
        combine(profileViewsTick, profileTick) { _, _ ->
            withContext(Dispatchers.IO) {
                mutex.withLock {
                    val cleanKey = userKey.trim()
                    if (cleanKey.isBlank()) return@withLock emptyList()
                    val root = readRootUnlocked()
                    val accKey = findAccountKeyByUsernameUnlocked(root, cleanKey) ?: return@withLock emptyList()
                    val acc = root.optJSONObject(accKey) ?: return@withLock emptyList()
                    val ownerUid = acc.optString("userId", accKey)
                    val arr = acc.optJSONArray("profileViews") ?: return@withLock emptyList()
                    val maxViewers = acc.optLong("maxProfileViewers", 0L).coerceIn(0L, 500L)
                    val list = mutableListOf<ProfileChatViewRecord>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val viewerUid = obj.optCleanString("viewerUid")
                            .ifBlank { obj.optCleanString("viewerAppUserId") }
                        val viewerHandle = obj.optCleanString("viewerUsername")
                        if (viewerUid.isBlank() && viewerHandle.isBlank()) continue

                        val localViewerKey = findAccountKeyByUsernameUnlocked(root, viewerUid)
                            ?: findAccountKeyByUsernameUnlocked(root, viewerHandle)
                        val localViewerAcc = localViewerKey?.let { root.optJSONObject(it) }
                        val resolvedName = localViewerAcc?.optCleanString("displayName")
                            ?.takeIf { it.isNotBlank() }
                            ?: obj.optCleanString("viewerName").ifBlank { viewerHandle.ifBlank { "Neon User" } }
                        val resolvedUsername = localViewerAcc?.optCleanString("username")
                            ?.takeIf { it.isNotBlank() }
                            ?: viewerHandle
                        val resolvedPhoto = localViewerAcc?.optNullableCleanString("photoData")
                            ?: obj.optNullableCleanString("viewerPhotoData")

                        list.add(
                            ProfileChatViewRecord(
                                id = obj.optCleanString("id").ifBlank { viewerUid.ifBlank { resolvedUsername } },
                                ownerUid = ownerUid,
                                viewerUid = viewerUid.ifBlank { resolvedUsername },
                                viewerAppUserId = obj.optCleanString("viewerAppUserId").ifBlank { viewerUid },
                                viewerName = resolvedName,
                                viewerUsername = resolvedUsername,
                                viewerPhotoData = resolvedPhoto,
                                viewType = obj.optCleanString("viewType", "profile_picture"),
                                viewedProfilePicture = obj.optBoolean("viewedProfilePicture", true),
                                openedChat = obj.optBoolean("openedChat", false),
                                seenByOwner = obj.optBoolean("seenByOwner", false),
                                viewCount = obj.optLong("viewCount", 1L).coerceAtLeast(1L),
                                viewedAtMs = obj.optLong("viewedAtMs", 0L)
                            )
                        )
                    }
                    val sorted = list.sortedByDescending { it.viewedAtMs }
                    if (maxViewers > 0L) sorted.take(maxViewers.toInt()) else sorted
                }
            }
        }.distinctUntilChanged()

    private fun recordProfileViewUnlocked(
        root: JSONObject,
        ownerAccKey: String,
        viewerUserId: String,
        viewerName: String,
        viewerUsername: String,
        viewerPhotoData: String?,
        viewType: String,
        viewedAtMs: Long
    ): Boolean {
        val ownerAcc = root.optJSONObject(ownerAccKey) ?: return false
        val ownerUid = ownerAcc.optString("userId", ownerAccKey)
        val ownerHandle = NomiChatRepository.normalizeUsername(ownerAcc.optString("username", ""))
        val normViewerId = NomiChatRepository.normalizeUsername(viewerUserId)
        val normViewerHandle = NomiChatRepository.normalizeUsername(viewerUsername)

        val isSelf = (viewerUserId.isNotBlank() && (viewerUserId == ownerAccKey || viewerUserId == ownerUid)) ||
            (ownerHandle.isNotBlank() && (normViewerHandle == ownerHandle || normViewerId == ownerHandle))
        if (isSelf) return false

        val cleanViewerUid = viewerUserId.trim().ifBlank { normViewerHandle }
        if (cleanViewerUid.isBlank() && normViewerHandle.isBlank()) return false

        val viewsArr = ownerAcc.optJSONArray("profileViews") ?: JSONArray()
        var existingObj: JSONObject? = null
        for (i in 0 until viewsArr.length()) {
            val item = viewsArr.optJSONObject(i) ?: continue
            val itemUid = item.optCleanString("viewerUid")
            val itemAppUid = item.optCleanString("viewerAppUserId")
            val itemHandle = NomiChatRepository.normalizeUsername(item.optCleanString("viewerUsername"))
            val matches = (cleanViewerUid.isNotBlank() && (itemUid == cleanViewerUid || itemAppUid == cleanViewerUid)) ||
                (normViewerHandle.isNotBlank() && (itemHandle == normViewerHandle || itemUid.equals(normViewerHandle, ignoreCase = true)))
            if (matches) {
                existingObj = item
                break
            }
        }

        val isProfilePic = viewType == "profile_picture" || viewType == "both"
        val isChatOpen = viewType == "chat_open" || viewType == "both"

        if (existingObj != null) {
            val prevMs = existingObj.optLong("viewedAtMs", 0L)
            val prevType = existingObj.optCleanString("viewType", "profile_picture")
            val alreadyPic = existingObj.optBoolean("viewedProfilePicture", false) || isProfilePic
            val alreadyChat = existingObj.optBoolean("openedChat", false) || isChatOpen
            val mergedType = when {
                alreadyPic && alreadyChat -> "both"
                alreadyChat -> "chat_open"
                else -> "profile_picture"
            }
            // Deduplicate identical tap events triggered within 400ms
            if (kotlin.math.abs(viewedAtMs - prevMs) < 400L && prevType == mergedType) {
                return false
            }
            val prevCount = existingObj.optLong("viewCount", 1L).coerceAtLeast(1L)
            existingObj.put("viewerUid", cleanViewerUid)
            if (viewerUserId.isNotBlank()) existingObj.put("viewerAppUserId", viewerUserId.trim())
            if (viewerName.isNotBlank()) existingObj.put("viewerName", viewerName.trim())
            if (viewerUsername.isNotBlank()) existingObj.put("viewerUsername", viewerUsername.trim().removePrefix("@"))
            if (!viewerPhotoData.isNullOrBlank()) existingObj.put("viewerPhotoData", viewerPhotoData)
            existingObj.put("viewedProfilePicture", alreadyPic)
            existingObj.put("openedChat", alreadyChat)
            existingObj.put("viewType", mergedType)
            existingObj.put("seenByOwner", false)
            existingObj.put("viewCount", prevCount + 1L)
            existingObj.put("viewedAtMs", maxOf(prevMs, viewedAtMs))
        } else {
            val newRecord = JSONObject().apply {
                put("id", cleanViewerUid.ifBlank { normViewerHandle })
                put("ownerUid", ownerUid)
                put("viewerUid", cleanViewerUid)
                put("viewerAppUserId", viewerUserId.trim().ifBlank { cleanViewerUid })
                put("viewerName", viewerName.trim().ifBlank { viewerUsername.ifBlank { "Neon User" } })
                put("viewerUsername", viewerUsername.trim().removePrefix("@"))
                put("viewerPhotoData", viewerPhotoData ?: JSONObject.NULL)
                put("viewedProfilePicture", isProfilePic)
                put("openedChat", isChatOpen)
                put("viewType", if (isProfilePic && isChatOpen) "both" else if (isChatOpen) "chat_open" else "profile_picture")
                put("seenByOwner", false)
                put("viewCount", 1L)
                put("viewedAtMs", viewedAtMs)
            }
            viewsArr.put(newRecord)
        }

        ownerAcc.put("profileViews", viewsArr)
        root.put(ownerAccKey, ownerAcc)
        return true
    }

    suspend fun recordProfileViewEvent(
        ownerCandidates: List<String>,
        viewerUserId: String,
        viewerName: String,
        viewerUsername: String,
        viewerPhotoData: String?,
        viewType: String,
        viewedAtMs: Long = System.currentTimeMillis()
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanCandidates = ownerCandidates.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (cleanCandidates.isEmpty()) return@withContext false
        mutex.withLock {
            val root = readRootUnlocked()
            val targetOwnerKey = cleanCandidates.firstNotNullOfOrNull {
                findAccountKeyByUsernameUnlocked(root, it)
            } ?: return@withLock false
            val modified = recordProfileViewUnlocked(
                root = root,
                ownerAccKey = targetOwnerKey,
                viewerUserId = viewerUserId,
                viewerName = viewerName,
                viewerUsername = viewerUsername,
                viewerPhotoData = viewerPhotoData,
                viewType = viewType,
                viewedAtMs = viewedAtMs
            )
            if (modified) {
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = false,
                    notifyMessages = false,
                    notifyStories = false,
                    notifyProfileViews = true
                )
            }
            modified
        }
    }

    suspend fun applyRemoteProfileChatView(
        currentUserId: String,
        payload: JSONObject
    ) = withContext(Dispatchers.IO) {
        val ownerCandidates = listOf(
            payload.optCleanString("ownerAuthUid"),
            payload.optCleanString("ownerUid"),
            payload.optCleanString("ownerUserId"),
            payload.optCleanString("ownerUsername"),
            payload.optCleanString("recipientUserId"),
            payload.optCleanString("recipientUsername"),
            payload.optCleanString("to"),
            payload.optCleanString("target"),
            payload.optCleanString("recipient")
        ).filter { it.isNotBlank() }.distinct()

        val viewerUserId = payload.optCleanString("viewerUserId")
            .ifBlank { payload.optCleanString("viewerUid") }
            .ifBlank { payload.optCleanString("viewerAppUserId") }
            .ifBlank { payload.optCleanString("senderUserId") }
            .ifBlank { payload.optCleanString("userId") }
            .ifBlank { payload.optCleanString("from") }
        val viewerUsername = payload.optCleanString("viewerUsername")
            .ifBlank { payload.optCleanString("senderUsername") }
            .ifBlank { payload.optCleanString("from") }
            .ifBlank { viewerUserId }
        val viewerName = payload.optCleanString("viewerName")
            .ifBlank { payload.optCleanString("senderDisplayName") }
            .ifBlank { viewerUsername }
        val viewerPhotoData = payload.optNullableCleanString("viewerPhotoData")
            ?: payload.optNullableCleanString("senderPhotoData")
        val viewType = payload.optCleanString("viewType", "profile_picture")
            .ifBlank { "profile_picture" }
        val viewedAtMs = payload.optLong("viewedAtMs", System.currentTimeMillis())
            .takeIf { it > 0L } ?: System.currentTimeMillis()

        if (viewerUserId.isBlank() && viewerUsername.isBlank()) return@withContext

        mutex.withLock {
            val root = readRootUnlocked()
            val selfKey = findAccountKeyByUsernameUnlocked(root, currentUserId)
            val resolvedOwnerKeys = ownerCandidates
                .mapNotNull { findAccountKeyByUsernameUnlocked(root, it) }
                .distinct()
            val targetOwnerKey = when {
                resolvedOwnerKeys.isNotEmpty() -> resolvedOwnerKeys.firstOrNull { it == selfKey } ?: resolvedOwnerKeys.first()
                ownerCandidates.any { candidate ->
                    val norm = NomiChatRepository.normalizeUsername(candidate)
                    candidate == currentUserId || (norm.isNotBlank() && norm == NomiChatRepository.normalizeUsername(currentUserId))
                } -> selfKey
                else -> null
            } ?: return@withLock

            val modified = recordProfileViewUnlocked(
                root = root,
                ownerAccKey = targetOwnerKey,
                viewerUserId = viewerUserId,
                viewerName = viewerName,
                viewerUsername = viewerUsername,
                viewerPhotoData = viewerPhotoData,
                viewType = viewType,
                viewedAtMs = viewedAtMs
            )
            if (modified) {
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = false,
                    notifyMessages = false,
                    notifyStories = false,
                    notifyProfileViews = true
                )
            }
        }
    }

    suspend fun markProfileViewsSeen(
        ownerKey: String,
        viewerUids: List<String> = emptyList()
    ) = withContext(Dispatchers.IO) {
        if (ownerKey.isBlank()) return@withContext
        val filterSet = viewerUids.map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
        mutex.withLock {
            val root = readRootUnlocked()
            val resolvedKey = findAccountKeyByUsernameUnlocked(root, ownerKey) ?: return@withLock
            val acc = root.optJSONObject(resolvedKey) ?: return@withLock
            val arr = acc.optJSONArray("profileViews") ?: return@withLock
            var changed = false
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optBoolean("seenByOwner", false)) continue
                val vUid = obj.optCleanString("viewerUid").lowercase()
                val vApp = obj.optCleanString("viewerAppUserId").lowercase()
                val vUser = obj.optCleanString("viewerUsername").lowercase()
                if (filterSet.isEmpty() || vUid in filterSet || vApp in filterSet || vUser in filterSet) {
                    obj.put("seenByOwner", true)
                    changed = true
                }
            }
            if (changed) {
                acc.put("profileViews", arr)
                root.put(resolvedKey, acc)
                writeRootUnlocked(
                    root = root,
                    notifyProfile = false,
                    notifyContacts = false,
                    notifyMessages = false,
                    notifyStories = false,
                    notifyProfileViews = true
                )
            }
        }
    }

    suspend fun applyRemoteProfileViewsSeen(currentUserId: String, payload: JSONObject) {
        val ownerKey = payload.optCleanString("ownerAuthUid")
            .ifBlank { payload.optCleanString("ownerUid") }
            .ifBlank { payload.optCleanString("ownerUsername") }
            .ifBlank { currentUserId }
        val viewerArr = payload.optJSONArray("viewerUids")
        val ids = buildList {
            if (viewerArr != null) {
                for (i in 0 until viewerArr.length()) {
                    viewerArr.optString(i).trim().takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
        }
        markProfileViewsSeen(ownerKey, ids)
    }

    suspend fun restoreOrMergeCloudUserProfile(
        uid: String,
        displayName: String,
        username: String,
        email: String,
        bio: String,
        dob: String,
        photoData: String?,
        bannerData: String?,
        profileVisibility: String,
        allowedViewerUids: List<String>,
        maxProfileViewers: Long,
        online: Boolean,
        showOnlineStatus: Boolean,
        verified: Boolean,
        accountStatus: String,
        themeMode: String,
        notificationsEnabled: Boolean?,
        smartAiEnabled: Boolean?,
        appLockPinHash: String
    ): NomiChatRepository.UsernameAuthResult = withContext(Dispatchers.IO) {
        val cleanUid = uid.trim()
        val cleanHandle = NomiChatRepository.normalizeUsername(username).take(40)
            .ifBlank { NomiChatRepository.normalizeUsername(email.substringBefore('@')).ifBlank { "user_${cleanUid.takeLast(5)}" } }
        val cleanName = displayName.trim().ifBlank { cleanHandle }.take(60)
        val cleanDob = dob.trim().ifBlank { "2000-01-01" }.take(20)
        mutex.withLock {
            val root = readRootUnlocked()
            val existingKey = findExistingGoogleKeyUnlocked(root, cleanUid, email)
                ?: findAccountKeyByUsernameUnlocked(root, cleanHandle)
            val targetKey = existingKey ?: cleanUid
            val acc = root.optJSONObject(targetKey) ?: JSONObject().apply {
                put("userId", cleanUid)
                put("contacts", JSONArray())
                put("messages", JSONObject())
                put("deletedIds", JSONArray())
                put("stories", JSONArray())
                put("createdAtSec", System.currentTimeMillis() / 1000L)
            }
            acc.put("userId", cleanUid)
            acc.put("displayName", cleanName)
            acc.put("username", cleanHandle)
            if (email.isNotBlank()) acc.put("email", email.trim())
            if (bio.isNotBlank()) acc.put("bio", bio.take(200))
            acc.put("dob", cleanDob)
            acc.put("provider", "google")
            if (!photoData.isNullOrBlank()) acc.put("photoData", photoData)
            if (!bannerData.isNullOrBlank()) acc.put("bannerData", bannerData)
            if (profileVisibility.isNotBlank()) acc.put("profileVisibility", ProfileVisibilityMode.fromKey(profileVisibility).key)
            if (allowedViewerUids.isNotEmpty()) acc.put("allowedViewerUids", JSONArray(allowedViewerUids))
            acc.put("maxProfileViewers", maxProfileViewers.coerceAtLeast(0L))
            acc.put("online", online && showOnlineStatus)
            acc.put("showOnlineStatus", showOnlineStatus)
            acc.put("verified", verified || isAdminEmail(email))
            if (accountStatus.isNotBlank()) acc.put("accountStatus", accountStatus)
            acc.put("updatedAtSec", System.currentTimeMillis() / 1000L)
            val settingsObj = acc.optJSONObject("settings") ?: JSONObject()
            if (themeMode.isNotBlank()) settingsObj.put("themeMode", themeMode)
            notificationsEnabled?.let { settingsObj.put("notificationsEnabled", it) }
            smartAiEnabled?.let { settingsObj.put("smartAiEnabled", it) }
            if (appLockPinHash.isNotBlank()) settingsObj.put("appLockPinHash", appLockPinHash)
            acc.put("settings", settingsObj)
            root.put(targetKey, acc)
            writeRootUnlocked(root)

            val isBanned = acc.optString("accountStatus", "active") == "banned" || acc.optBoolean("bannedByAdmin", false)
            if (isBanned) {
                NomiChatRepository.UsernameAuthResult.Banned(
                    userId = cleanUid,
                    username = cleanHandle,
                    displayName = cleanName,
                    photoData = photoData?.takeIf { it.isNotBlank() }
                )
            } else {
                NomiChatRepository.UsernameAuthResult.Success(
                    userId = cleanUid,
                    username = cleanHandle,
                    displayName = cleanName,
                    dob = cleanDob,
                    email = email.trim(),
                    emailVerified = verified || isAdminEmail(email),
                    isNewUser = false
                )
            }
        }
    }

    suspend fun upsertCloudContactThread(
        ownerKey: String,
        thread: ChatThread
    ) = withContext(Dispatchers.IO) {
        if (ownerKey.isBlank() || thread.id.isBlank()) return@withContext
        mutex.withLock {
            val root = readRootUnlocked()
            val resolvedKey = findAccountKeyByUsernameUnlocked(root, ownerKey) ?: return@withLock
            val acc = root.optJSONObject(resolvedKey) ?: return@withLock
            val deletedArr = acc.optJSONArray("deletedIds") ?: JSONArray()
            for (i in 0 until deletedArr.length()) {
                if (deletedArr.optString(i) == thread.id) return@withLock
            }
            val contacts = acc.optJSONArray("contacts") ?: JSONArray()
            var existingObj: JSONObject? = null
            for (i in 0 until contacts.length()) {
                val c = contacts.optJSONObject(i) ?: continue
                val sameId = c.optString("id") == thread.id
                val samePeer = thread.peerUid.isNotBlank() && c.optString("peerUid") == thread.peerUid
                val sameHandle = thread.username.isNotBlank() && c.optString("username").equals(thread.username, ignoreCase = true)
                if (sameId || (thread.threadType == "chat" && (samePeer || sameHandle))) {
                    existingObj = c
                    break
                }
            }
            if (existingObj == null) {
                val obj = JSONObject().apply {
                    put("id", thread.id)
                    put("userId", resolvedKey)
                    put("name", thread.name.ifBlank { thread.username }.ifBlank { "Neon User" })
                    put("username", thread.username)
                    put("phone", thread.phone.ifBlank { if (thread.username.isNotBlank()) "@${thread.username}" else "" })
                    put("threadType", thread.threadType.ifBlank { "chat" })
                    put("bio", thread.bio)
                    if (!thread.photoData.isNullOrBlank()) put("photoData", thread.photoData) else put("photoData", JSONObject.NULL)
                    if (!thread.bannerData.isNullOrBlank()) put("bannerData", thread.bannerData) else put("bannerData", JSONObject.NULL)
                    put("online", thread.online)
                    put("typing", false)
                    put("unreadCount", thread.unreadCount)
                    put("lastMessageText", thread.lastMessageText)
                    put("lastMessageFromMe", thread.lastMessageFromMe)
                    put("lastMessageTimeLabel", thread.lastMessageTimeLabel)
                    put("lastMessageReceiptStatus", thread.lastMessageReceiptStatus)
                    put("lastMessageId", thread.lastMessageId)
                    put("pinned", thread.pinned)
                    put("locked", thread.locked)
                    put("blocked", thread.blocked)
                    put("archived", thread.archived)
                    put("muted", thread.muted)
                    put("disappearingSeconds", thread.disappearingSeconds)
                    put("chatTheme", thread.chatTheme.ifBlank { "classic" })
                    put("customRenamed", thread.customRenamed)
                    put("peerUid", thread.peerUid)
                    put("isRegisteredPeer", thread.isRegisteredPeer)
                    put("verified", thread.verified)
                    put("accountStatus", thread.accountStatus.ifBlank { "active" })
                    put("createdAtSec", thread.createdAt?.seconds ?: (System.currentTimeMillis() / 1000L))
                    put("updatedAtSec", thread.updatedAt?.seconds ?: (System.currentTimeMillis() / 1000L))
                }
                contacts.put(obj)
            } else {
                existingObj.put("pinned", thread.pinned)
                existingObj.put("locked", thread.locked)
                existingObj.put("blocked", thread.blocked)
                existingObj.put("archived", thread.archived)
                existingObj.put("muted", thread.muted)
                existingObj.put("disappearingSeconds", thread.disappearingSeconds)
                existingObj.put("chatTheme", thread.chatTheme.ifBlank { "classic" })
                if (thread.customRenamed && thread.name.isNotBlank()) {
                    existingObj.put("name", thread.name)
                    existingObj.put("customRenamed", true)
                }
                if (thread.peerUid.isNotBlank()) existingObj.put("peerUid", thread.peerUid)
                if (thread.username.isNotBlank()) existingObj.put("username", thread.username)
            }
            acc.put("contacts", contacts)
            root.put(resolvedKey, acc)
            writeRootUnlocked(
                root = root,
                notifyProfile = false,
                notifyContacts = true,
                notifyMessages = false,
                notifyStories = false
            )
        }
    }

    suspend fun applySyncedCloudMessage(
        ownerKey: String,
        cloudDocId: String,
        isFromMe: Boolean,
        peerUid: String,
        peerUsername: String,
        peerDisplayName: String,
        peerPhotoData: String?,
        text: String,
        messageType: String,
        mediaData: String?,
        durationSec: Long,
        timeLabel: String,
        createdAtMs: Long,
        receiptStatus: String,
        isOneSeen: Boolean,
        isOpened: Boolean,
        aiGenerated: Boolean,
        replyToText: String?,
        replyToSender: String?,
        replyToMessageId: String?,
        markReadIfContactId: String? = null
    ): String? = withContext(Dispatchers.IO) {
        if (ownerKey.isBlank() || cloudDocId.isBlank()) return@withContext null
        val nowSec = (createdAtMs / 1000L).coerceAtLeast(1L)
        mutex.withLock {
            val root = readRootUnlocked()
            val resolvedKey = findAccountKeyByUsernameUnlocked(root, ownerKey) ?: return@withLock null
            val acc = root.optJSONObject(resolvedKey) ?: return@withLock null
            if (readDeletedMessageIdsSetUnlocked(acc).contains(cloudDocId)) {
                return@withLock null
            }

            consolidateDuplicateChatThreadsUnlocked(root, resolvedKey, acc)
            val contacts = acc.optJSONArray("contacts") ?: JSONArray()
            val msgsObj = acc.optJSONObject("messages") ?: JSONObject()

            val cleanPeerHandle = NomiChatRepository.normalizeUsername(peerUsername)
            var matchedContact: JSONObject? = null
            var targetCid = ""
            for (i in 0 until contacts.length()) {
                val c = contacts.optJSONObject(i) ?: continue
                if (c.optString("threadType", "chat") != "chat") continue
                val cPeer = c.optString("peerUid", "")
                val cHandle = NomiChatRepository.normalizeUsername(c.optString("username", ""))
                if ((peerUid.isNotBlank() && cPeer == peerUid) ||
                    (cleanPeerHandle.isNotBlank() && cHandle == cleanPeerHandle)
                ) {
                    matchedContact = c
                    targetCid = c.optString("id")
                    break
                }
            }

            if (matchedContact == null) {
                targetCid = "c_${UUID.randomUUID().toString().take(8)}"
                val fallbackHandle = cleanPeerHandle.ifBlank { peerUid }
                val newContact = JSONObject().apply {
                    put("id", targetCid)
                    put("userId", resolvedKey)
                    put("name", peerDisplayName.ifBlank { fallbackHandle }.ifBlank { "Neon User" })
                    put("username", fallbackHandle)
                    put("phone", if (fallbackHandle.isNotBlank()) "@$fallbackHandle" else "")
                    put("threadType", "chat")
                    put("bio", "")
                    if (!peerPhotoData.isNullOrBlank()) put("photoData", peerPhotoData) else put("photoData", JSONObject.NULL)
                    put("bannerData", JSONObject.NULL)
                    put("online", false)
                    put("typing", false)
                    put("unreadCount", 0L)
                    put("lastMessageText", text.take(1000))
                    put("lastMessageFromMe", isFromMe)
                    put("lastMessageTimeLabel", timeLabel)
                    put("lastMessageReceiptStatus", receiptStatus)
                    put("lastMessageId", cloudDocId)
                    put("hasCallHistory", messageType == "call")
                    put("lastCallDirection", if (messageType == "call") { if (isFromMe) "outgoing" else "incoming" } else "")
                    put("lastCallTimeLabel", if (messageType == "call") timeLabel else "")
                    put("lastCallAtSec", if (messageType == "call") nowSec else 0L)
                    put("pinned", false)
                    put("locked", false)
                    put("blocked", false)
                    put("archived", false)
                    put("muted", false)
                    put("disappearingSeconds", 0L)
                    put("chatTheme", "classic")
                    put("peerUid", peerUid)
                    put("isRegisteredPeer", true)
                    put("accountStatus", "active")
                    put("reportCount", 0L)
                    put("reportedBy", JSONArray())
                    put("createdAtSec", nowSec)
                    put("updatedAtSec", nowSec)
                }
                contacts.put(newContact)
                matchedContact = newContact
            }

            if (matchedContact.optBoolean("blocked", false)) {
                return@withLock targetCid
            }

            val msgArr = msgsObj.optJSONArray(targetCid) ?: JSONArray()
            var existingMsg: JSONObject? = null
            for (i in 0 until msgArr.length()) {
                val m = msgArr.optJSONObject(i) ?: continue
                if (m.optString("id") == cloudDocId || m.optString("senderMessageId") == cloudDocId) {
                    existingMsg = m
                    break
                }
            }

            if (existingMsg != null) {
                var modified = false
                val existingRank = receiptStatusRank(existingMsg.optString("receiptStatus", MessageReceiptStatus.SENT.key))
                val incomingRank = receiptStatusRank(receiptStatus)
                if (incomingRank > existingRank) {
                    existingMsg.put("receiptStatus", receiptStatus)
                    modified = true
                }
                if (isOpened && !existingMsg.optBoolean("isOpened", false)) {
                    existingMsg.put("isOpened", true)
                    existingMsg.put("opened", true)
                    modified = true
                }
                if (modified) {
                    refreshContactPreviewFromMessagesUnlocked(acc, targetCid)
                    acc.put("messages", msgsObj)
                    acc.put("contacts", contacts)
                    root.put(resolvedKey, acc)
                    writeRootUnlocked(
                        root = root,
                        notifyProfile = false,
                        notifyContacts = true,
                        notifyMessages = true,
                        notifyStories = false
                    )
                }
                return@withLock targetCid
            }

            val isActiveOpen = !markReadIfContactId.isNullOrBlank() &&
                (markReadIfContactId == targetCid || resolveContactIdUnlocked(acc, markReadIfContactId) == targetCid)
            val resolvedReceipt = if (!isFromMe && isActiveOpen) {
                MessageReceiptStatus.READ.key
            } else {
                receiptStatus
            }

            val msgJson = JSONObject().apply {
                put("id", cloudDocId)
                put("userId", resolvedKey)
                put("contactId", targetCid)
                put("sender", if (isFromMe) "me" else "them")
                put("text", text)
                put("messageType", messageType.ifBlank { "text" })
                if (!mediaData.isNullOrBlank()) put("mediaData", mediaData) else put("mediaData", JSONObject.NULL)
                put("durationSec", durationSec)
                put("expiresAtMs", 0L)
                put("timeLabel", timeLabel)
                put("aiGenerated", aiGenerated)
                put("receiptStatus", resolvedReceipt)
                put("isOneSeen", isOneSeen)
                put("isOpened", isOpened)
                put("opened", isOpened)
                put("senderMessageId", cloudDocId)
                if (!replyToText.isNullOrBlank()) put("replyToText", replyToText)
                if (!replyToSender.isNullOrBlank()) put("replyToSender", replyToSender)
                if (!replyToMessageId.isNullOrBlank()) put("replyToMessageId", replyToMessageId)
                put("createdAtSec", nowSec)
                put("createdAtNanos", ((createdAtMs % 1000L) * 1_000_000L).toInt())
            }

            val listMsgs = mutableListOf<JSONObject>()
            for (i in 0 until msgArr.length()) {
                msgArr.optJSONObject(i)?.let { listMsgs.add(it) }
            }
            listMsgs.add(msgJson)
            listMsgs.sortWith(
                compareBy<JSONObject>(
                    { it.optLong("createdAtSec", 0L) },
                    { it.optInt("createdAtNanos", 0) }
                )
            )
            val sortedArr = JSONArray()
            listMsgs.forEach { sortedArr.put(it) }
            msgsObj.put(targetCid, sortedArr)

            if (!isFromMe && !isActiveOpen && resolvedReceipt != MessageReceiptStatus.READ.key) {
                val prevUnread = matchedContact.optLong("unreadCount", 0L)
                matchedContact.put("unreadCount", prevUnread + 1L)
                if (!matchedContact.optBoolean("muted", false)) {
                    _incomingAlerts.tryEmit(
                        IncomingMessageAlert(
                            contactId = targetCid,
                            senderName = matchedContact.optString("name", peerDisplayName.ifBlank { cleanPeerHandle }),
                            senderHandle = cleanPeerHandle,
                            text = text,
                            recipientUserId = resolvedKey
                        )
                    )
                }
            }
            if (!peerPhotoData.isNullOrBlank() && matchedContact.isNull("photoData")) {
                matchedContact.put("photoData", peerPhotoData)
            }
            matchedContact.put("updatedAtSec", maxOf(matchedContact.optLong("updatedAtSec", 0L), nowSec))
            acc.put("messages", msgsObj)
            acc.put("contacts", contacts)
            refreshContactPreviewFromMessagesUnlocked(acc, targetCid)
            root.put(resolvedKey, acc)
            writeRootUnlocked(
                root = root,
                notifyProfile = false,
                notifyContacts = true,
                notifyMessages = true,
                notifyStories = false
            )
            targetCid
        }
    }
}

class LocalNomiRepository(private val store: LocalAuthStore) : NomiDataSource {
    override val requiresInitialCloudSetup: Boolean = false
    override val incomingAlerts: Flow<IncomingMessageAlert> = store.incomingAlerts

    override suspend fun setUserPresence(userId: String, online: Boolean) {
        store.setUserPresence(userId, online)
    }

    override fun observeUserProfile(userId: String): Flow<UserProfile?> =
        store.observeProfile(userId)

    override fun observeContacts(userId: String): Flow<List<ChatThread>> =
        store.observeContacts(userId)

    override fun observeMessages(userId: String, contactId: String): Flow<List<ChatMessage>> =
        store.observeMessages(userId, contactId)

    override fun observeStories(userId: String): Flow<List<StoryItem>> =
        store.observeStories(userId)

    override fun observeStoryViews(userId: String, storyId: String): Flow<List<StoryViewRecord>> =
        store.observeStoryViews(userId, storyId)

    override fun observeViewers(authUid: String): Flow<List<ProfileChatViewRecord>> =
        store.observeProfileViews(authUid)

    override suspend fun recordViewEvent(
        ownerAuthUid: String,
        viewerUserId: String,
        viewerName: String,
        viewerUsername: String,
        viewerPhotoData: String?,
        viewType: String,
        ownerUsername: String
    ) {
        store.recordProfileViewEvent(
            ownerCandidates = listOf(ownerAuthUid, ownerUsername),
            viewerUserId = viewerUserId,
            viewerName = viewerName,
            viewerUsername = viewerUsername,
            viewerPhotoData = viewerPhotoData,
            viewType = viewType
        )
    }

    override suspend fun markAllViewsSeen(ownerAuthUid: String, viewerUids: List<String>) {
        store.markProfileViewsSeen(ownerAuthUid, viewerUids)
    }

    override suspend fun postStory(
        userId: String,
        mediaData: String,
        caption: String,
        storyFont: String,
        mediaType: String,
        musicTag: String,
        overlayText: String,
        overlayColorHex: Long,
        overlayYFraction: Double,
        overlayXFraction: Double,
        stickersJson: String,
        drawingJson: String,
        cropMode: String,
        rotationDegrees: Long
    ): Result<String> = store.postStory(
        usernameKey = userId,
        mediaData = mediaData,
        caption = caption,
        storyFont = storyFont,
        mediaType = mediaType,
        musicTag = musicTag,
        overlayText = overlayText,
        overlayColorHex = overlayColorHex,
        overlayYFraction = overlayYFraction,
        overlayXFraction = overlayXFraction,
        stickersJson = stickersJson,
        drawingJson = drawingJson,
        cropMode = cropMode,
        rotationDegrees = rotationDegrees
    )

    override suspend fun recordStoryView(userId: String, storyId: String): Result<Unit> =
        store.recordStoryView(userId, storyId)

    override suspend fun reactToStory(
        userId: String,
        storyId: String,
        liked: Boolean?,
        reactionEmoji: String?
    ): Result<Unit> = store.reactToStory(userId, storyId, liked, reactionEmoji)

    override suspend fun replyToStory(
        userId: String,
        story: StoryItem,
        replyText: String
    ): Result<Unit> = store.replyToStory(userId, story, replyText)

    override suspend fun deleteStory(userId: String, storyId: String): Result<Unit> =
        store.deleteStory(userId, storyId)

    override suspend fun purgeExpiredStories(userId: String) =
        store.purgeExpiredStories(userId)

    override suspend fun updateProfile(
        userId: String,
        displayName: String?,
        username: String?,
        bio: String?,
        dob: String?,
        photoData: String?,
        bannerData: String?
    ): Result<String?> = store.updateProfile(userId, displayName, username, bio, dob, photoData, bannerData)

    override suspend fun updatePrivacySettings(
        userId: String,
        profileVisibility: String,
        allowedViewerUids: List<String>,
        maxProfileViewers: Long,
        showOnlineStatus: Boolean
    ): Result<Unit> = store.updatePrivacySettings(userId, profileVisibility, allowedViewerUids, maxProfileViewers, showOnlineStatus)

    override suspend fun changePassword(
        userId: String,
        currentPassword: String,
        newPassword: String
    ): Result<Unit> = store.changePassword(userId, currentPassword, newPassword)

    override suspend fun refreshUserData(userId: String): Result<Unit> =
        store.refreshUserData(userId)

    override suspend fun syncAccountSettings(
        userId: String,
        themeMode: ThemeMode?,
        notificationsEnabled: Boolean?,
        smartAiEnabled: Boolean?,
        appLockPinHash: String?
    ) = store.updateAccountSettings(
        usernameKey = userId,
        themeMode = themeMode,
        notificationsEnabled = notificationsEnabled,
        smartAiEnabled = smartAiEnabled,
        appLockPinHash = appLockPinHash
    )

    override suspend fun lookupUserByUsername(
        username: String,
        viewerUserId: String
    ): Result<DirectoryLookupResult?> = store.lookupUserByUsername(username, viewerUserId)

    override suspend fun addContact(
        userId: String,
        name: String,
        username: String,
        phone: String,
        threadType: String,
        peerUid: String,
        isRegisteredPeer: Boolean,
        peerPhotoData: String?,
        peerBio: String
    ): Result<String> = store.addContact(
        usernameKey = userId,
        name = name,
        contactUsername = username,
        phone = phone,
        threadType = threadType,
        peerUid = peerUid,
        isRegisteredPeer = isRegisteredPeer,
        peerPhotoDataOverride = peerPhotoData,
        peerBioOverride = peerBio
    )

    override suspend fun setContactTyping(
        userId: String,
        contactId: String,
        isTyping: Boolean
    ): Result<Unit> = store.setContactTyping(userId, contactId, isTyping)

    override suspend fun sendMessage(
        userId: String,
        contactId: String,
        sender: String,
        text: String,
        aiGenerated: Boolean,
        incrementUnreadIfThem: Boolean,
        messageType: String,
        mediaData: String?,
        durationSec: Long,
        replyToText: String?,
        replyToSender: String?,
        replyToMessageId: String?,
        isOneSeen: Boolean,
        isOpened: Boolean
    ): Result<Unit> = store.sendMessage(
        usernameKey = userId,
        contactId = contactId,
        sender = sender,
        text = text,
        aiGenerated = aiGenerated,
        incrementUnreadIfThem = incrementUnreadIfThem,
        messageType = messageType,
        mediaData = mediaData,
        durationSec = durationSec,
        replyToText = replyToText,
        replyToSender = replyToSender,
        replyToMessageId = replyToMessageId,
        isOneSeen = isOneSeen,
        isOpened = isOpened
    )

    override suspend fun markMessageOpened(
        userId: String,
        contactId: String,
        messageId: String
    ): Result<Unit> = store.markMessageOpened(userId, contactId, messageId)

    override suspend fun deleteMessage(
        userId: String,
        contactId: String,
        messageId: String
    ): Result<Unit> = store.deleteMessage(userId, contactId, messageId)

    override suspend fun markThreadRead(userId: String, contactId: String): Result<Unit> =
        store.markThreadRead(userId, contactId)

    override suspend fun toggleLockChat(
        userId: String,
        contactId: String,
        locked: Boolean
    ): Result<Unit> = store.toggleLockChat(userId, contactId, locked)

    override suspend fun toggleBlockChat(
        userId: String,
        contactId: String,
        blocked: Boolean
    ): Result<Unit> = store.toggleBlockChat(userId, contactId, blocked)

    override suspend fun toggleArchiveChat(
        userId: String,
        contactId: String,
        archived: Boolean
    ): Result<Unit> = store.toggleArchiveChat(userId, contactId, archived)

    override suspend fun toggleMuteChat(
        userId: String,
        contactId: String,
        muted: Boolean
    ): Result<Unit> = store.toggleMuteChat(userId, contactId, muted)

    override suspend fun setDisappearingMessages(
        userId: String,
        contactId: String,
        seconds: Long
    ): Result<Unit> = store.setDisappearingMessages(userId, contactId, seconds)

    override suspend fun setChatTheme(
        userId: String,
        contactId: String,
        themeKey: String
    ): Result<Unit> = store.setChatTheme(userId, contactId, themeKey)

    override suspend fun clearChatMessages(
        userId: String,
        contactId: String
    ): Result<Unit> = store.clearChatMessages(userId, contactId)

    override suspend fun renameChat(
        userId: String,
        contactId: String,
        newName: String
    ): Result<Unit> = store.renameChat(userId, contactId, newName)

    override suspend fun deleteChatPermanently(
        userId: String,
        contactId: String
    ): Result<Unit> = store.deleteChatPermanently(userId, contactId)

    override suspend fun reportUserAccount(
        userId: String,
        contact: ChatThread,
        reporterUsername: String,
        reason: String
    ): Result<ReportOutcome> = store.reportUserAccount(userId, contact, reporterUsername)

    override suspend fun submitBanAppeal(
        userId: String,
        username: String,
        displayName: String,
        appealMessage: String,
        aiRecommendation: String,
        aiRiskLevel: String,
        aiAnalysis: String,
        aiPrompt: String
    ): Result<Unit> = store.submitBanAppeal(
        usernameKey = username.ifBlank { userId },
        appealMessage = appealMessage,
        aiRecommendation = aiRecommendation,
        aiRiskLevel = aiRiskLevel,
        aiAnalysis = aiAnalysis,
        aiPrompt = aiPrompt
    )
}
