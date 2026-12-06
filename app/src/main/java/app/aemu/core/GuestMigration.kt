package app.aemu.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import app.aemu.AppPrefs
import app.aemu.R
import java.io.File
import java.nio.file.Files

/** Stages only selected package installations and files from shared storage for a freshly initialized guest. */
object GuestMigration {
    data class Selection(val packages: Set<String>, val folders: Set<String>)
    data class Choices(val apps: Map<String, String>, val folders: List<String>)

    val freshDirectories = setOf("data", "cache", "metadata", "debug_ramdisk", "persist", "efs")
    private val sharedFolders = listOf("Documents", "Download", "DCIM", "Pictures", "Music", "Movies")
    private val baseFirst = compareBy<File> { it.name != "base.apk" }.thenBy { it.name }

    private fun queue(paths: VmPaths) = File(paths.dir, "pending-migration")
    private fun realDirectory(file: File) = file.isDirectory && !Files.isSymbolicLink(file.toPath())
    private fun realFile(file: File) = file.isFile && !Files.isSymbolicLink(file.toPath())
    private fun File.children() = listFiles().orEmpty().asList()

    // Match Android PackageInstallerService.isStageName. These APKs are not installed yet.
    private fun isInstallerStage(name: String): Boolean =
        ((name.startsWith("vmdl") || name.startsWith("smdl")) && name.endsWith(".tmp")) ||
            name.startsWith("smdl2tmp")

    private fun installedApks(paths: VmPaths): Map<String, List<File>> {
        val installed = File(paths.root, "data/app")
        if (!realDirectory(installed)) return emptyMap()
        val groups = installed.children().flatMap { item ->
            if (realDirectory(item) && item.name.startsWith("~~")) item.children() else listOf(item)
        }
        return groups.filterNot { isInstallerStage(it.name) }.mapNotNull { entry ->
            val files = when {
                realDirectory(entry) -> entry.children().filter { realFile(it) && it.extension == "apk" }
                realFile(entry) && entry.extension == "apk" -> listOf(entry)
                else -> emptyList()
            }.sortedWith(baseFirst)
            val name = entry.name.removeSuffix(".apk").substringBefore('-')
            if (files.isEmpty() || !name.matches(Regex("[a-zA-Z][a-zA-Z0-9_.]*"))) null
            else name to files
        }.toMap()
    }

    private fun shared(paths: VmPaths) = listOfNotNull(Sdcard.hostDir(paths), File(paths.root, "data/media/0"))
        .filter(::realDirectory).distinct()

    fun choices(ctx: Context, paths: VmPaths): Choices {
        val labels = installedApks(paths).mapValues { (name, files) ->
            val base = files.first()
            val info = ctx.packageManager.getPackageArchiveInfo(base.path, 0)?.applicationInfo
            info?.apply { sourceDir = base.path; publicSourceDir = base.path }
            info?.loadLabel(ctx.packageManager)?.toString() ?: name
        }.toSortedMap()
        val shared = shared(paths)
        return Choices(labels, sharedFolders.filter { folder -> shared.any { realDirectory(File(it, folder)) } })
    }

    fun prepare(source: GuestImage, from: VmPaths, to: VmPaths, selection: Selection, cancelled: () -> Boolean): Boolean {
        val pending = queue(to)
        val apks = installedApks(from)
        val initializeMagisk = MagiskCore.PACKAGE in selection.packages &&
            source.settings.magisk && MagiskCore.info(from.root) != null && MagiskSupport.offered(source, to.root)
        if (initializeMagisk) {
            if (cancelled()) error("cancelled")
            val apk = File(from.root, MagiskCore.APK_COPY).takeIf(::realFile)
                ?: apks.getValue(MagiskCore.PACKAGE).first()
            MagiskCore.install(to.root, apk)
            MagiskCore.copyInstalledModules(from.root, to.root, cancelled)
        }
        selection.packages.forEach { name ->
            // The Magisk initializer queues its own manager APK for first boot.
            if (initializeMagisk && name == MagiskCore.PACKAGE) return@forEach
            val files = apks.getValue(name)
            val target = File(pending, "apps/$name")
            files.forEach { copyFile(it, File(target, it.name), cancelled) }
        }
        for (root in shared(from).asReversed()) {
            for (folder in sharedFolders.filter { it in selection.folders }) {
                val source = File(root, folder)
                if (realDirectory(source)) copyTree(source, File(pending, "files/$folder"), cancelled)
            }
        }
        return initializeMagisk
    }

    private fun copyTree(source: File, target: File, cancelled: () -> Boolean) {
        if (cancelled()) error("cancelled")
        when {
            realDirectory(source) -> source.children().forEach { copyTree(it, File(target, it.name), cancelled) }
            realFile(source) -> copyFile(source, target, cancelled)
        }
    }

    private fun copyFile(source: File, target: File, cancelled: () -> Boolean) {
        if (cancelled()) error("cancelled")
        target.parentFile?.mkdirs()
        val temporary = File.createTempFile(".aemu-copy-", ".tmp", target.parentFile)
        try {
            source.copyTo(temporary, overwrite = true)
            if (cancelled()) error("cancelled")
            check(temporary.renameTo(target)) { "Could not save ${target.name}" }
        } finally {
            temporary.delete()
        }
    }

    /** Processes the queue after Android has booted and retains failed items for the next boot. */
    fun applyPending(ctx: Context, vm: GuestVm) {
        val pending = queue(vm.paths)
        if (!pending.isDirectory || vm.recoveryMode) return
        val card = Sdcard.hostDir(vm.paths) ?: return
        val localized = AppPrefs.wrap(ctx)
        val apps = File(pending, "apps")
        val files = File(pending, "files")
        val cancelled = { vm.state != GuestVm.State.RUNNING }
        for (item in files.children()) {
            runCatching {
                copyTree(item, File(card, "Migration/${item.name}"), cancelled)
                item.deleteRecursively()
            }.onFailure { vm.log("migration: ${it.message}") }
        }
        val installer = ApkInstaller(localized, vm, "aemu-migration-install")
        for (item in apps.children()) {
            if (cancelled()) return
            val parts = item.children().filter(::realFile).sortedWith(baseFirst)
            if (parts.isEmpty()) continue
            val result = installer.installHostApp(parts, item.name) { item.deleteRecursively() }
            vm.log("migration: $result")
        }
        val complete = apps.children().isEmpty() && files.children().isEmpty()
        if (complete) pending.deleteRecursively()
        if (!cancelled()) Handler(Looper.getMainLooper()).post {
            Toast.makeText(localized, if (complete) R.string.migration_finished else R.string.migration_pending, Toast.LENGTH_LONG).show()
        }
    }
}
