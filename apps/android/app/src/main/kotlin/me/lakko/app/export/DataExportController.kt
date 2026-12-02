// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.export

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.lakko.app.export.ExportModel.Part

/** What the export page shows (`docs/ux/settings.md` section 9). */
public sealed interface ExportPhase {
    public data object Choosing : ExportPhase
    public data class Running(val step: ExportStep, val fraction: Float) : ExportPhase
    public data class Done(val name: String, val size: Long) : ExportPhase
    public data object Failed : ExportPhase
}

/** The progress bar's position for a step. */
public fun exportFraction(step: ExportStep, withMedia: Boolean): Float = when (step) {
    ExportStep.Preparing -> 0.02f
    is ExportStep.PartFile -> 0.05f
    is ExportStep.Files -> 0.1f + 0.8f * step.done / maxOf(step.total, 1)
    is ExportStep.Chats -> (if (withMedia) 0.9f else 0.1f) +
        (if (withMedia) 0.08f else 0.88f) * step.done / maxOf(step.total, 1)
}

/**
 * The export page's state and work. Lives in a ViewModel so a rotation keeps
 * the export running; leaving the page cancels it through [stop].
 */
public class DataExportController(
    private val source: DataExportSource,
    private val resolver: ContentResolver,
) : ViewModel() {
    private val mutableChosen = MutableStateFlow(Part.entries.filter { it.defaultOn }.toSet())
    public val chosen: StateFlow<Set<Part>> = mutableChosen.asStateFlow()

    private val mutableSizes = MutableStateFlow<DataExportSizes?>(null)
    public val sizes: StateFlow<DataExportSizes?> = mutableSizes.asStateFlow()

    private val mutablePhase = MutableStateFlow<ExportPhase>(ExportPhase.Choosing)
    public val phase: StateFlow<ExportPhase> = mutablePhase.asStateFlow()

    private var job: Job? = null
    private var target: Uri? = null

    init {
        viewModelScope.launch {
            val sizes = withContext(Dispatchers.Default) {
                try {
                    DataExportSizes.estimate(source)
                } catch (cause: CancellationException) {
                    throw cause
                } catch (cause: Throwable) {
                    Log.w(TAG, "size estimate failed (${cause.javaClass.simpleName})")
                    DataExportSizes(emptyMap())
                }
            }
            mutableSizes.value = sizes
        }
    }

    public fun toggle(part: Part) {
        mutableChosen.update { if (part in it) it - part else it + part }
    }

    /** The suggested file name, for the save dialog. */
    public fun suggestedName(): String =
        ExportModel.archiveName(source.username(), java.time.LocalDate.now())

    /** The person chose where to save; write the archive there. */
    public fun start(uri: Uri) {
        if (job?.isActive == true) return
        target = uri
        val parts = mutableChosen.value
        val withMedia = Part.MEDIA in parts
        mutablePhase.value = ExportPhase.Running(ExportStep.Preparing, 0f)
        job = viewModelScope.launch {
            try {
                val size = withContext(Dispatchers.IO) {
                    val out = resolver.openOutputStream(uri, "wt") ?: error("no output stream")
                    out.buffered().use { stream ->
                        CoreExportSink().use { sink ->
                            DataExportWriter(source, sink, stream).write(parts) { step ->
                                mutablePhase.value = ExportPhase.Running(step, exportFraction(step, withMedia))
                            }
                        }
                    }
                }
                mutablePhase.value = ExportPhase.Done(displayName(uri) ?: suggestedName(), size)
            } catch (cause: CancellationException) {
                withContext(NonCancellable) { deletePartial(uri) }
                throw cause
            } catch (cause: Throwable) {
                Log.w(TAG, "export failed (${cause.javaClass.simpleName})")
                withContext(NonCancellable) { deletePartial(uri) }
                mutablePhase.value = ExportPhase.Failed
            }
        }
    }

    /** Cancel: stop at once and delete the partial file. */
    public fun stop() {
        job?.cancel()
        job = null
        mutablePhase.value = ExportPhase.Choosing
    }

    /** Back to the choices after an error. */
    public fun retry() {
        mutablePhase.value = ExportPhase.Choosing
    }

    private suspend fun deletePartial(uri: Uri) = withContext(Dispatchers.IO) {
        try {
            DocumentsContract.deleteDocument(resolver, uri)
        } catch (cause: Throwable) {
            Log.w(TAG, "partial file not deleted (${cause.javaClass.simpleName})")
        }
    }

    private fun displayName(uri: Uri): String? = try {
        resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Throwable) {
        null
    }

    override fun onCleared() {
        job?.cancel()
    }

    private companion object {
        const val TAG = "DataExport"
    }
}
