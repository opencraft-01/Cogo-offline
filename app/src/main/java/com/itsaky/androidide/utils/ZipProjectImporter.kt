/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.itsaky.androidide.utils

import android.content.Context
import android.net.Uri
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/**
 * Imports an Android/Gradle project that was handed over as a `.zip` archive.
 *
 * This is the "open a project from a zip" flow: the user picks a `.zip` (a GitHub
 * "Download ZIP", a project exported from another IDE, a shared backup), the archive is
 * unpacked into a staging directory under the app cache, the project root inside it is
 * located -- GitHub zips wrap everything in a single `repo-branch/` folder, exports often
 * carry a `build/` tree alongside the sources -- and that root is moved into the projects
 * directory, from where it opens exactly like any project picked from the list.
 *
 * Everything here runs off the UI thread and never throws: every failure is reported as
 * [Result.Failure] so the caller can show a message instead of crashing.
 */
object ZipProjectImporter {
	private val log = LoggerFactory.getLogger(ZipProjectImporter::class.java)

	/** Largest archive accepted for import (1 GiB). Guards against a picked video/split dump. */
	private const val MAX_ARCHIVE_BYTES = 1L * 1024L * 1024L * 1024L

	/** Largest total unpacked size accepted (3 GiB). Guards against a zip bomb. */
	private const val MAX_EXTRACTED_BYTES = 3L * 1024L * 1024L * 1024L

	/** Most entries accepted in one archive. Guards against an archive of millions of tiny files. */
	private const val MAX_ENTRIES = 50_000

	/** How deep below the archive root the project directory is looked for. */
	private const val MAX_PROJECT_SEARCH_DEPTH = 4

	/**
	 * Directory names that are never part of a project's sources: build outputs, VCS and IDE
	 * metadata, and the resource forks macOS adds to a zip. Skipping them keeps an imported
	 * project clean and stops a stale `build/` tree from shadowing the real one.
	 */
	private val IGNORED_DIRS = setOf("__MACOSX", ".git", ".gradle", ".idea", "build", "node_modules")

	private val IGNORED_FILES = setOf(".DS_Store", "Thumbs.db")

	sealed interface Result {
		/** [projectDir] is the project inside the projects directory, ready to be opened. */
		data class Success(
			val projectDir: File,
		) : Result

		data class Failure(
			val error: Error,
			val detail: String? = null,
		) : Result
	}

	enum class Error {
		/** The picked file is not a zip at all (or is truncated/corrupt). */
		NOT_A_ZIP,

		/** The zip unpacked fine but holds no Gradle/Android project. */
		NO_PROJECT_FOUND,

		/** The archive, or what it expands to, is beyond the import limits. */
		TOO_LARGE,

		/** Reading the picked document or writing the project failed. */
		IO_ERROR,
	}

	/**
	 * Copies [uri] into the app cache, unpacks it and moves the project it contains into
	 * [projectsRoot]. Blocking; call it from an IO dispatcher.
	 */
	fun importFromUri(
		context: Context,
		uri: Uri,
		projectsRoot: File,
	): Result {
		val workDir = File(context.cacheDir, "zip-import/${System.currentTimeMillis()}")
		if (!workDir.mkdirs() && !workDir.isDirectory) {
			return Result.Failure(Error.IO_ERROR, "Cannot create ${workDir.absolutePath}")
		}

		try {
			val archive = File(workDir, "archive.zip")
			copyUriToFile(context, uri, archive)?.let { return it }

			val extractDir = File(workDir, "extracted")
			if (!extractDir.mkdirs() && !extractDir.isDirectory) {
				return Result.Failure(Error.IO_ERROR, "Cannot create ${extractDir.absolutePath}")
			}

			when (val unpack = unpack(archive, extractDir)) {
				is Result.Failure -> return unpack
				else -> Unit
			}

			val projectRoot =
				findProjectRoot(extractDir)
					?: return Result.Failure(Error.NO_PROJECT_FOUND, "No project directory in the archive")

			val destination = uniqueDestination(projectsRoot, projectRoot.name)
			moveInto(projectRoot, destination)
			log.info("Imported project from zip into {}", destination.absolutePath)
			return Result.Success(destination)
		} catch (e: IOException) {
			log.error("Failed to import project from zip", e)
			return Result.Failure(Error.IO_ERROR, e.message)
		} catch (e: SecurityException) {
			log.error("Failed to import project from zip", e)
			return Result.Failure(Error.IO_ERROR, e.message)
		} finally {
			// The staging copy is disposable in every outcome -- success included, since the
			// project itself was moved out of it above.
			workDir.deleteRecursively()
		}
	}

	/** Copies [uri] into [destination], returning the failure to report, or null on success. */
	private fun copyUriToFile(
		context: Context,
		uri: Uri,
		destination: File,
	): Result.Failure? {
		val input =
			try {
				context.contentResolver.openInputStream(uri)
			} catch (e: IOException) {
				log.error("Cannot open {}", uri, e)
				null
			} catch (e: SecurityException) {
				log.error("Cannot open {}", uri, e)
				null
			} ?: return Result.Failure(Error.IO_ERROR, "Cannot open the selected file")

		input.use { stream ->
			try {
				FileOutputStream(destination).use { out -> copyBounded(stream, out, MAX_ARCHIVE_BYTES) }
			} catch (e: TooLargeException) {
				return Result.Failure(Error.TOO_LARGE, "Archive is larger than 1 GB")
			} catch (e: IOException) {
				log.error("Cannot copy the selected file", e)
				return Result.Failure(Error.IO_ERROR, e.message)
			}
		}
		return null
	}

	private fun unpack(
		archive: File,
		destination: File,
	): Result {
		var entryCount = 0
		var totalBytes = 0L
		val destinationPath = destination.canonicalPath

		try {
			ZipInputStream(BufferedInputStream(FileInputStream(archive))).use { zip ->
				while (true) {
					val entry =
						try {
							zip.nextEntry
						} catch (e: ZipException) {
							log.warn("Malformed zip entry in {}", archive.name, e)
							return Result.Failure(Error.NOT_A_ZIP, e.message)
						} ?: break

					if (++entryCount > MAX_ENTRIES) {
						return Result.Failure(Error.TOO_LARGE, "Archive holds more than $MAX_ENTRIES entries")
					}

					val target = resolveEntry(destination, destinationPath, entry.name)
					if (target == null) {
						zip.closeEntry()
						continue
					}

					if (entry.isDirectory) {
						target.mkdirs()
						zip.closeEntry()
						continue
					}

					target.parentFile?.mkdirs()
					try {
						FileOutputStream(target).use { out ->
							totalBytes += copyBounded(zip, out, MAX_EXTRACTED_BYTES - totalBytes)
						}
					} catch (e: TooLargeException) {
						return Result.Failure(Error.TOO_LARGE, "Archive expands to more than 3 GB")
					}
					zip.closeEntry()
				}
			}
		} catch (e: ZipException) {
			// ZipInputStream reports "not a zip" lazily, on the first nextEntry call.
			log.warn("Not a zip archive: {}", archive.name, e)
			return Result.Failure(Error.NOT_A_ZIP, e.message)
		} catch (e: IOException) {
			log.error("Failed to unpack {}", archive.name, e)
			return Result.Failure(Error.IO_ERROR, e.message)
		}

		return Result.Success(destination)
	}

	/**
	 * Maps one zip entry name to a file under [root], or null when the entry is to be skipped.
	 *
	 * Entries that would land outside [root] ("zip slip": `../../etc/passwd`, or an absolute
	 * path) are dropped rather than trusted -- the archive comes from wherever the user
	 * downloaded it, so its entry names are untrusted input.
	 */
	private fun resolveEntry(
		root: File,
		rootPath: String,
		entryName: String,
	): File? {
		val normalized = entryName.replace('\\', '/').trimStart('/')
		if (normalized.isEmpty()) {
			return null
		}

		val segments = normalized.split('/')
		if (segments.any { it == ".." }) {
			log.warn("Skipping zip entry escaping the archive root: {}", entryName)
			return null
		}
		val fileName = segments.lastOrNull()
		if (fileName != null && fileName in IGNORED_FILES) {
			return null
		}
		if (segments.dropLast(1).any { it in IGNORED_DIRS }) {
			return null
		}

		val target = File(root, normalized)
		val targetPath = target.canonicalPath
		if (targetPath != rootPath && !targetPath.startsWith("$rootPath${File.separator}")) {
			log.warn("Skipping zip entry outside the archive root: {}", entryName)
			return null
		}
		return target
	}

	/**
	 * Finds the directory inside [root] that holds the project.
	 *
	 * A real Android project (an `app` module with a build script) wins over a weaker match
	 * (any Gradle build script), so a repo that keeps a sample project next to its own
	 * `build.gradle` still opens the sample rather than the repo root. Shallower candidates
	 * win over deeper ones.
	 */
	private fun findProjectRoot(root: File): File? =
		searchProjectRoot(root, ::isValidProjectDirectory) ?: searchProjectRoot(root, ::looksLikeGradleProject)

	private fun searchProjectRoot(
		root: File,
		predicate: (File) -> Boolean,
	): File? {
		if (predicate(root)) {
			return root
		}

		var level = listOf(root)
		repeat(MAX_PROJECT_SEARCH_DEPTH) {
			val next = mutableListOf<File>()
			for (directory in level) {
				val children =
					directory.listFiles()?.filter {
						it.isDirectory && it.name !in IGNORED_DIRS && !it.name.startsWith(".")
					} ?: continue

				for (child in children) {
					if (predicate(child)) {
						return child
					}
					next += child
				}
			}
			if (next.isEmpty()) {
				return null
			}
			level = next
		}
		return null
	}

	/**
	 * A Gradle project of any kind. Looser than [isValidProjectDirectory], which insists on an
	 * Android `app` module: a plain JVM/Kotlin project is still something this IDE can open.
	 */
	private fun looksLikeGradleProject(directory: File): Boolean =
		File(directory, "settings.gradle").exists() ||
			File(directory, "settings.gradle.kts").exists() ||
			File(directory, "build.gradle").exists() ||
			File(directory, "build.gradle.kts").exists() ||
			File(directory, "AndroidManifest.xml").exists()

	/** `[projectsRoot]/name`, or `name-2`, `name-3`... when that name is already taken. */
	private fun uniqueDestination(
		projectsRoot: File,
		rawName: String,
	): File {
		projectsRoot.mkdirs()
		val name = sanitizeName(rawName)
		var candidate = File(projectsRoot, name)
		var index = 2
		while (candidate.exists()) {
			candidate = File(projectsRoot, "$name-$index")
			index++
		}
		return candidate
	}

	private fun sanitizeName(rawName: String): String {
		val cleaned = rawName.trim().replace(Regex("[^A-Za-z0-9._-]"), "-").trim('-', '.')
		return cleaned.ifEmpty { "project" }
	}

	/** Moves [source] to [destination], falling back to a copy when the rename is refused (SD card). */
	private fun moveInto(
		source: File,
		destination: File,
	) {
		if (source.renameTo(destination)) {
			return
		}
		source.copyRecursively(destination, overwrite = true)
		source.deleteRecursively()
	}

	private fun copyBounded(
		input: InputStream,
		output: OutputStream,
		limit: Long,
	): Long {
		val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
		var written = 0L
		while (true) {
			val read = input.read(buffer)
			if (read < 0) {
				return written
			}
			written += read
			if (written > limit) {
				throw TooLargeException()
			}
			output.write(buffer, 0, read)
		}
	}

	private class TooLargeException : IOException("Archive exceeds the import size limit")
}
