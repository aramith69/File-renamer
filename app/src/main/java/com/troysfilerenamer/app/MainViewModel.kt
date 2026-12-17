package com.troysfilerenamer.app

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val files = SafFiles(app.contentResolver)
    private val smb = SmbFiles()
    private val smbPrefs = SmbPrefs(app)
    private var scanJob: Job? = null

    val folders = mutableStateListOf<FolderEntry>()

    var candidates by mutableStateOf<List<Candidate>>(emptyList())
        private set
    var selected by mutableStateOf<Set<Long>>(emptySet())
        private set
    var statuses by mutableStateOf<Map<Long, String>>(emptyMap())
        private set
    var scanning by mutableStateOf(false)
        private set
    var renaming by mutableStateOf(false)
        private set
    var progress by mutableStateOf("")
        private set
    var renamedTotal by mutableStateOf(0)
        private set
    var showOnlyChanges by mutableStateOf(true)
    var message by mutableStateOf<String?>(null)
    /** Files that could not be renamed, with the reason; shown in a dialog after a run. */
    var report by mutableStateOf<List<String>>(emptyList())

    // ---------- NAS (network) folders ----------
    var nasOpen by mutableStateOf(false)
        private set
    /** Set once logged in to the NAS (share is blank until a drive is chosen). */
    var nasLogin by mutableStateOf<SmbServer?>(null)
        private set
    var nasShares by mutableStateOf<List<String>>(emptyList())
        private set
    /** Set once a shared drive is chosen; then [nasPath] and [nasDirs] show its folders. */
    var nasServer by mutableStateOf<SmbServer?>(null)
        private set
    var nasPath by mutableStateOf("")
        private set
    var nasDirs by mutableStateOf<List<String>>(emptyList())
        private set
    var nasLoading by mutableStateOf(false)
        private set
    var nasError by mutableStateOf<String?>(null)
        private set
    var nasSaved by mutableStateOf<SmbServer?>(null)
        private set

    fun openNas() {
        nasSaved = smbPrefs.load()
        nasLogin = null
        nasShares = emptyList()
        nasServer = null
        nasError = null
        nasPath = ""
        nasDirs = emptyList()
        nasOpen = true
    }

    fun closeNas() {
        nasOpen = false
        nasLogin = null
        nasServer = null
        nasError = null
    }

    /** Back from the drive list to the login form. */
    fun nasBackToLogin() {
        nasLogin = null
        nasShares = emptyList()
        nasError = null
    }

    /**
     * Logs in and lists the NAS's shared drives. If [shareIn] is filled in, goes straight into
     * that share instead. Accepts what people paste: 192.168.1.20, \\NAS, smb://NAS/Share/Folder.
     */
    fun nasConnect(hostIn: String, user: String, pass: String, shareIn: String) {
        var host = hostIn.trim().removePrefix("smb://").trimStart('\\', '/')
        val fromHost = host.substringAfter('/', host.substringAfter('\\', "")).trim('/', '\\')
        host = host.substringBefore('/').substringBefore('\\')
        if (host.isBlank()) {
            nasError = "Enter your NAS address first."
            return
        }
        val shareParts = (shareIn.ifBlank { fromHost }).trim().trim('\\', '/')
            .split('/', '\\').filter { it.isNotBlank() }
        val login = SmbServer(host, "", user.trim(), pass)
        nasError = null
        nasLoading = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (shareParts.isEmpty()) {
                    val shares = smb.listShares(login)
                    withContext(Dispatchers.Main) {
                        smbPrefs.save(login)
                        nasLogin = login
                        nasShares = shares
                        nasServer = null
                        if (shares.isEmpty()) nasError = "Logged in, but the NAS shows no shared drives. Type the share name below instead."
                    }
                } else {
                    val server = login.copy(share = shareParts.first())
                    val path = shareParts.drop(1).joinToString("\\")
                    val dirs = smb.listFolders(server, path)
                    withContext(Dispatchers.Main) {
                        smbPrefs.save(login)
                        nasLogin = login
                        nasShares = emptyList()
                        nasServer = server
                        nasPath = path
                        nasDirs = dirs
                    }
                }
            } catch (e: Exception) {
                val text = smb.friendly(e)
                withContext(Dispatchers.Main) { nasError = text }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) { nasLoading = false }
            }
        }
    }

    fun nasPickShare(name: String) {
        val login = nasLogin ?: return
        nasServer = login.copy(share = name)
        nasPath = ""
        nasDirs = emptyList()
        loadFolders()
    }

    private fun loadFolders() {
        val server = nasServer ?: return
        val path = nasPath
        nasLoading = true
        nasError = null
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val dirs = smb.listFolders(server, path)
                withContext(Dispatchers.Main) { nasDirs = dirs }
            } catch (e: Exception) {
                val text = smb.friendly(e)
                withContext(Dispatchers.Main) {
                    nasDirs = emptyList()
                    nasError = text
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) { nasLoading = false }
            }
        }
    }

    fun nasEnter(dir: String) {
        nasPath = if (nasPath.isEmpty()) dir else nasPath + "\\" + dir
        loadFolders()
    }

    /** Up one folder; from the top of a drive, back to the list of drives. */
    fun nasUp() {
        if (nasPath.isEmpty()) {
            nasServer = null
            nasDirs = emptyList()
            nasError = null
            if (nasShares.isEmpty()) nasLogin = null   // came straight in by share name
            return
        }
        nasPath = nasPath.substringBeforeLast('\\', "")
        loadFolders()
    }

    fun nasUse() {
        val server = nasServer ?: return
        val where = server.share + (if (nasPath.isEmpty()) "" else "/" + nasPath.replace('\\', '/'))
        val target = SmbTarget(server, nasPath)
        if (folders.none { it.smb == target }) {
            folders.add(FolderEntry(null, "NAS: ${server.host}/$where", target))
        }
        closeNas()
    }

    fun isDone(id: Long): Boolean = statuses[id]?.startsWith("✓") == true

    fun addFolder(uri: Uri) {
        if (folders.any { it.uri == uri }) return
        try {
            getApplication<Application>().contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: Exception) {
            // Permission lasts for this session even if it can't be kept.
        }
        val ctx = getApplication<Application>()
        val canWrite = ctx.checkUriPermission(
            uri, android.os.Process.myPid(), android.os.Process.myUid(),
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!canWrite) {
            message = "Android only gave read access to that folder, so files can't be renamed there. " +
                "Pick a folder inside it instead (not the top of the drive or Download itself)."
        }
        viewModelScope.launch(Dispatchers.IO) {
            val label = files.rootName(uri)
            withContext(Dispatchers.Main) {
                if (folders.none { it.uri == uri }) folders.add(FolderEntry(uri, label))
            }
        }
    }

    fun removeFolder(entry: FolderEntry) {
        folders.remove(entry)
    }

    fun startScan() {
        if (folders.isEmpty()) {
            message = "Add at least one folder first."
            return
        }
        scanJob?.cancel()
        candidates = emptyList()
        selected = emptySet()
        statuses = emptyMap()
        progress = ""
        scanning = true
        val roots = folders.toList()
        scanJob = viewModelScope.launch(Dispatchers.IO) {
            val found = ArrayList<Candidate>()
            val problems = ArrayList<String>()
            try {
                for (root in roots) {
                    try {
                        val t = root.smb
                        if (t != null) {
                            found.addAll(smb.scan(this, t.server, t.path) { p -> progress = p })
                        } else if (root.uri != null) {
                            found.addAll(files.scan(this, root.uri, { p -> progress = p }))
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        problems.add("${root.label}: ${smb.friendly(e)}")
                    }
                }
                val changed = found.count { it.changed }
                withContext(Dispatchers.Main) {
                    candidates = found
                    selected = found.filter { it.changed }.map { it.id }.toSet()
                    message = "Found ${found.size} episode files, $changed to rename"
                    if (problems.isNotEmpty()) report = problems
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) { scanning = false }
            }
        }
    }

    fun cancelScan() {
        scanJob?.cancel()
    }

    fun toggle(id: Long) {
        selected = if (id in selected) selected - id else selected + id
    }

    fun selectAll() {
        selected = candidates.filter { it.changed && !isDone(it.id) }.map { it.id }.toSet()
    }

    fun selectNone() {
        selected = emptySet()
    }

    fun clearResults() {
        candidates = emptyList()
        selected = emptySet()
        statuses = emptyMap()
        renamedTotal = 0
    }

    fun dismissReport() {
        report = emptyList()
    }

    fun renameSelected() {
        val todo = candidates.filter { it.id in selected && it.changed && !isDone(it.id) }
        if (todo.isEmpty() || renaming) return
        renaming = true
        report = emptyList()
        viewModelScope.launch(Dispatchers.IO) {
            var ok = 0
            val problems = ArrayList<String>()
            val pending = HashMap<Long, SafFiles.RenameResult>()

            // Pushes finished results into the on-screen list, in batches so thousands of files stay fast.
            suspend fun flush() {
                if (pending.isEmpty()) return
                val batch = HashMap(pending)
                pending.clear()
                withContext(NonCancellable + Dispatchers.Main) {
                    statuses = statuses + batch.mapValues { (_, r) -> (if (r.ok) "✓ " else "✗ ") + r.text }
                    candidates = candidates.map { c ->
                        val r = batch[c.id]
                        if (r != null && r.ok) c.copy(oldName = r.finalName ?: c.newName, docUri = r.newUri ?: c.docUri, smbPath = r.newSmbPath ?: c.smbPath) else c
                    }
                }
            }

            try {
                for (c in todo) {
                    val r = if (c.smbServer != null) smb.rename(c) else files.rename(c)
                    pending[c.id] = r
                    if (r.ok) ok++ else if (problems.size < 100) problems.add("${c.oldName}\n   ${r.text}")
                    if (pending.size >= 10) flush()
                }
            } finally {
                flush()
                smb.closeAll()
                withContext(NonCancellable + Dispatchers.Main) {
                    val doneIds = todo.map { it.id }.toSet()
                    selected = selected - doneIds
                    renamedTotal += ok
                    renaming = false
                    report = problems
                    val bad = todo.size - ok
                    message = "Renamed $ok file" + (if (ok == 1) "" else "s") +
                        (if (bad > 0) ", $bad could not be renamed" else "")
                }
            }
        }
    }
}
