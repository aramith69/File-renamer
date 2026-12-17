package com.troysfilerenamer.app

import android.content.Context
import android.net.Uri
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.protocol.commons.EnumWithValue
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Where a NAS share is and how to log in. [domain] is normally blank. */
data class SmbServer(
    val host: String,
    val share: String,
    val user: String,
    val pass: String,
    val domain: String = "",
)

/** Remembers the last NAS login. The password is stored encrypted on the phone. */
class SmbPrefs(private val context: Context) {
    private fun prefs() = EncryptedSharedPreferences.create(
        context,
        "nas_login",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    fun load(): SmbServer? = try {
        val p = prefs()
        val host = p.getString("host", null)
        val share = p.getString("share", null)
        if (host == null || share == null) null
        else SmbServer(host, share, p.getString("user", "") ?: "", p.getString("pass", "") ?: "")
    } catch (e: Exception) {
        null
    }

    fun save(s: SmbServer) {
        try {
            prefs().edit()
                .putString("host", s.host).putString("share", s.share)
                .putString("user", s.user).putString("pass", s.pass)
                .apply()
        } catch (e: Exception) {
            // Not being able to remember the login is not fatal.
        }
    }
}

/**
 * Scanning and renaming on a NAS over SMB (the Windows file-sharing protocol QNAP, Synology
 * and most routers speak). Connections are reused while a scan or rename run is going.
 * Call [closeAll] when a run finishes.
 */
class SmbFiles {

    private val nextId = AtomicLong(1_000_000)

    private class Live(
        val client: SMBClient,
        val conn: Connection,
        val session: Session,
        val share: DiskShare,
    ) {
        fun close() {
            try { share.close() } catch (_: Exception) {}
            try { session.close() } catch (_: Exception) {}
            try { conn.close() } catch (_: Exception) {}
            try { client.close() } catch (_: Exception) {}
        }
    }

    private val live = HashMap<SmbServer, Live>()

    private fun config() = SmbConfig.builder()
        .withTimeout(20, TimeUnit.SECONDS)
        .withSoTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun authFor(server: SmbServer) =
        if (server.user.isBlank()) AuthenticationContext.guest()
        else AuthenticationContext(server.user, server.pass.toCharArray(), server.domain)

    /** The shared drives on the NAS (hidden admin shares such as IPC$ are left out). */
    fun listShares(server: SmbServer): List<String> {
        val client = SMBClient(config())
        try {
            client.connect(server.host).use { conn ->
                conn.authenticate(authFor(server)).use { session ->
                    val transport = SMBTransportFactories.SRVSVC.getTransport(session)
                    return ServerService(transport).shares0
                        .map { it.netName }
                        .filter { !it.endsWith("$") }
                        .sortedBy { it.lowercase() }
                }
            }
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun connect(server: SmbServer): Live {
        val client = SMBClient(config())
        try {
            val conn = client.connect(server.host)
            val session = conn.authenticate(authFor(server))
            val share = session.connectShare(server.share) as DiskShare
            return Live(client, conn, session, share)
        } catch (e: Exception) {
            try { client.close() } catch (_: Exception) {}
            throw e
        }
    }

    private fun share(server: SmbServer): DiskShare = live.getOrPut(server) { connect(server) }.share

    private fun drop(server: SmbServer) {
        live.remove(server)?.close()
    }

    fun closeAll() {
        live.values.forEach { it.close() }
        live.clear()
    }

    /** Turns the library's technical errors into something a person can act on. */
    fun friendly(e: Throwable): String {
        val m = (e.message ?: "") + " " + (e.cause?.message ?: "")
        return when {
            "LOGON_FAILURE" in m || "WRONG_PASSWORD" in m -> "Wrong username or password"
            "ACCESS_DENIED" in m -> "Access denied. This user may not have write permission on that share or folder."
            "BAD_NETWORK_NAME" in m -> "The NAS has no share with that name"
            "OBJECT_NAME_NOT_FOUND" in m || "OBJECT_PATH_NOT_FOUND" in m -> "File or folder not found"
            "SHARING_VIOLATION" in m -> "The file is in use (playing or being downloaded)"
            "NAME_COLLISION" in m || "OBJECT_NAME_COLLISION" in m -> "A file with that name already exists"
            "timed out" in m.lowercase() || "timeout" in m.lowercase() ->
                "Couldn't reach the NAS (timed out). Check the address and that you're on the same Wi-Fi or Tailscale."
            "refused" in m.lowercase() || "UnknownHost" in e.javaClass.simpleName || "unresolved" in m.lowercase() ->
                "Couldn't reach the NAS. Check the address and that file sharing (SMB/CIFS) is turned on."
            else -> e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        }
    }

    private fun skip(name: String) =
        name == "." || name == ".." || name.startsWith("@") || name.startsWith(".@") ||
            name.startsWith("#recycle", ignoreCase = true) || name.startsWith("$")

    private class Listing(val files: List<String>, val dirs: List<String>)

    private fun list(share: DiskShare, path: String): Listing {
        val files = ArrayList<String>()
        val dirs = ArrayList<String>()
        for (info in share.list(path)) {
            val n = info.fileName
            if (skip(n)) continue
            val isDir = EnumWithValue.EnumUtils.isSet(info.fileAttributes, FileAttributes.FILE_ATTRIBUTE_DIRECTORY)
            if (isDir) dirs.add(n) else files.add(n)
        }
        return Listing(files, dirs)
    }

    /** Folder names directly inside [path] (for the folder browser). Opens its own short connection. */
    fun listFolders(server: SmbServer, path: String): List<String> {
        try {
            return list(share(server), path).dirs.sortedBy { it.lowercase() }
        } catch (e: Exception) {
            drop(server)
            throw e
        } finally {
            closeAll()
        }
    }

    private fun join(parent: String, name: String) = if (parent.isEmpty()) name else "$parent\\$name"

    fun scan(
        scope: CoroutineScope,
        server: SmbServer,
        startPath: String,
        onProgress: (String) -> Unit,
    ): List<Candidate> {
        val out = ArrayList<Candidate>()
        val label = listOf(server.share) + startPath.split('\\').filter { it.isNotBlank() }
        try {
            walk(scope, server, share(server), startPath, label, out, onProgress)
        } finally {
            closeAll()
        }
        return out
    }

    private fun walk(
        scope: CoroutineScope,
        server: SmbServer,
        share: DiskShare,
        path: String,
        names: List<String>,
        out: MutableList<Candidate>,
        onProgress: (String) -> Unit,
    ) {
        scope.ensureActive()
        val listing = try {
            list(share, path)
        } catch (e: Exception) {
            if (path == "") throw e   // can't even read the top folder: report it
            return                      // a sub-folder we can't read is skipped
        }

        val videos = listing.files.filter { Naming.isVideo(it) }
        if (videos.isNotEmpty()) {
            onProgress(names.joinToString(" / "))
            val show = Naming.showName(names)
            if (show.isNotBlank()) {
                val dirNames = HashSet<String>()
                listing.files.forEach { dirNames.add(it.lowercase()) }
                listing.dirs.forEach { dirNames.add(it.lowercase()) }
                val dirKey = "smb://${server.host}/${server.share}|$path"
                val dirLabel = names.joinToString(" / ")
                for (v in videos.sortedBy { it.lowercase() }) {
                    val se = Naming.parseSeasonEpisode(v) ?: continue
                    out.add(
                        Candidate(
                            id = nextId.getAndIncrement(),
                            docUri = Uri.EMPTY,
                            dirKey = dirKey,
                            dirLabel = dirLabel,
                            show = show,
                            oldName = v,
                            newName = Naming.buildNewName(show, se.first, se.second, v),
                            season = se.first,
                            episode = se.second,
                            dirNames = dirNames,
                            smbServer = server,
                            smbPath = join(path, v),
                        )
                    )
                }
            }
        }
        for (d in listing.dirs.sortedBy { it.lowercase() }) {
            walk(scope, server, share, join(path, d), names + d, out, onProgress)
        }
    }

    private fun fail(text: String) = SafFiles.RenameResult(false, text)

    /** Renames one NAS file and checks it really changed. Never overwrites. */
    fun rename(c: Candidate): SafFiles.RenameResult {
        val server = c.smbServer ?: return fail("Not a NAS file")
        val newLower = c.newName.lowercase()
        val oldLower = c.oldName.lowercase()
        if (newLower in c.dirNames && newLower != oldLower) {
            return fail("A file with that name already exists")
        }
        val oldPath = c.smbPath
        val parent = oldPath.substringBeforeLast('\\', "")
        val newPath = join(parent, c.newName)
        return try {
            val sh = share(server)
            if (!sh.fileExists(oldPath)) {
                return fail("File not found on the NAS (moved or already renamed). Scan again.")
            }
            sh.open(
                oldPath,
                EnumSet.of(AccessMask.DELETE),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null,
            ).use { it.rename(newPath) }

            if (!sh.fileExists(newPath)) {
                return fail("The NAS said OK but the new name isn't there")
            }
            c.dirNames.remove(oldLower)
            c.dirNames.add(newLower)
            SafFiles.RenameResult(true, "Renamed", c.docUri, c.newName, newPath)
        } catch (e: Exception) {
            drop(server)   // reconnect for the next file
            fail(friendly(e))
        }
    }
}
