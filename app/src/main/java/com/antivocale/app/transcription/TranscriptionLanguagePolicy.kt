package com.antivocale.app.transcription

import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.catalog.CatalogEntry
import kotlinx.coroutines.flow.first

/** Resolve the default against the model actually being configured, including
 * benchmark targets and sibling retries. Explicit selections need no model lookup. */
internal suspend fun PreferencesManager.preferredLanguageFor(offered: suspend () -> Set<String>): String {
    val saved = transcriptionLanguage.first()
    if (saved.isNotBlank() && saved != TranscriptionLanguagePolicy.PREF_SYSTEM) return saved
    return TranscriptionLanguagePolicy.preferredPin(saved, preferredLanguages.first(), offered())
}

/**
 * R6: what [TranscriptionLanguagePolicy.support] judges a language against.
 * [LanguageSupportLookup] maps a backend id to one at the I/O boundary.
 */
sealed interface LanguageTarget {
    /** A bundled-catalog entry; [offered] is what
     *  [TranscriptionLanguagePolicy.offeredLanguages] returns for the
     *  INSTALLED variant (the codes it conditions on), [declared] what
     *  [TranscriptionLanguagePolicy.declaredLanguages] returns for it (the
     *  codes it transcribes at all, conditioning or not). */
    data class BuiltIn(
        val entry: CatalogEntry,
        val offered: Set<String>,
        val declared: Set<String>,
    ) : LanguageTarget

    /** A user-imported model. */
    data class External(val record: ExternalModelRecord) : LanguageTarget

    /** No language contract the app can read: the LLM (Gemma), the remote
     *  offload, an unknown id. */
    data object Opaque : LanguageTarget
}

/**
 * Maps the saved transcription-language preference to the language string a
 * backend receives, and derives the language codes the Settings picker offers
 * for the active backend.
 *
 * [preferredLanguageFor] resolves untouched "system" and blank defaults to
 * the primary language when supported. Explicit "auto" stays unrestricted.
 * The backend adapters below treat any unresolved sentinel as detection.
 * A concrete code is pinned and passes through. Single-language variants are
 * NOT resolved here: [SherpaBackend.forcedLanguage] forces them (Whisper
 * Distil-IT → "it") AFTER this mapping, so it keeps winning over anything
 * this policy resolves.
 *
 * Pure Kotlin, no Android imports, so every mapping is JVM-testable
 * (AudioDurationPolicy pattern).
 */
object TranscriptionLanguagePolicy {

    /** Explicit Auto is unrestricted. A model with no primary-language support
     * must never receive a guessed secondary pin for unknown speech. */
    fun preferredPin(saved: String, preferred: List<String>, offered: Set<String>): String {
        if (saved.isNotBlank() && saved != PREF_SYSTEM) return saved
        return preferred.firstOrNull()?.takeIf { it in offered } ?: PREF_AUTO
    }

    /** Legacy sentinel for the untouched default, resolved before model setup. */
    const val PREF_SYSTEM = "system"

    /** Preference sentinel: explicit model-side auto-detection. */
    const val PREF_AUTO = "auto"

    /**
     * TASK-547: pin to the phone's locale language. The pre-1.12 behavior
     * restored as an explicit choice: no install changes its default; users
     * whose phone matches their speech get the old reliability back by
     * picking this. Resolves through the same offline/stream mappings, with
     * the locale code injected by the caller (the policy stays pure Kotlin).
     */
    const val PREF_PHONE = "phone"

    /** Both sentinels and a blank legacy value mean "no pin" (model-side detection). */
    private fun isAutoDetect(preference: String): Boolean =
        preference == PREF_AUTO || preference == PREF_SYSTEM || preference.isBlank()

    /**
     * Offline passLanguage entries (Whisper): no pin maps to "" (model-side
     * detection); a pinned code passes through; "phone" resolves to the
     * caller-supplied locale code ("" when the locale is unreadable, so the
     * model falls back to detection).
     */
    fun resolveOffline(preference: String, phoneLanguage: String? = null): String = when {
        isAutoDetect(preference) -> ""
        preference == PREF_PHONE -> phoneLanguage ?: ""
        else -> preference
    }

    /**
     * Online languageOption entries (Nemotron): no pin maps to "auto" (the
     * per-stream auto-detect option), a concrete code passes; "phone"
     * resolves to the locale code (auto when unreadable).
     */
    fun resolveStream(preference: String, phoneLanguage: String? = null): String = when {
        isAutoDetect(preference) -> PREF_AUTO
        preference == PREF_PHONE -> phoneLanguage ?: PREF_AUTO
        else -> preference
    }

    /**
     * The per-entry language wiring, shared by every config-builder site (the
     * orchestrator load path and the Model benchmark, so the benchmark always
     * measures what transcription would actually run with): languageOption
     * (online Nemotron) resolves per-stream, passLanguage (offline Whisper)
     * resolves the offline mapping, everything else gets "".
     * [phoneLanguage] carries the device locale for the PREF_PHONE sentinel
     * (null means the locale was unreadable; detection applies).
     */
    fun resolveForEntry(entry: CatalogEntry, preference: String, phoneLanguage: String? = null): String = when {
        entry.flags.languageOption -> resolveStream(preference, phoneLanguage)
        entry.flags.passLanguage -> resolveOffline(preference, phoneLanguage)
        else -> ""
    }

    /**
     * Whether a catalog entry's decode reads the language at all: the same
     * flag axis [resolveForEntry] dispatches on. An entry with neither flag
     * (Parakeet, Qwen3-ASR, GigaAM, Gemma) always resolves "", so a pin
     * recorded against it would claim a conditioning that never happened.
     */
    fun conditionsOnLanguage(entry: CatalogEntry): Boolean =
        entry.flags.languageOption || entry.flags.passLanguage

    /**
     * Whether an EXTERNAL record's decode reads the language: its family's
     * capability (Whisper, SenseVoice, Canary do; Transducer, including
     * streaming zipformer, and CTC do not). The one rule [externalOverride]
     * and [offeredLanguagesForExternal] gate on.
     */
    fun conditionsOnLanguage(record: ExternalModelRecord): Boolean =
        ModelFamilySupport.forFamily(record.family).languageCapable

    /**
     * TASK-458: the language codes the ACTIVE backend conditions on, driving
     * the Settings picker (GH #78). Dispatch mirrors [resolveForEntry]'s axis
     * (the catalog flags), not backend ids, so a future entry carrying either
     * flag is picked up without another branch here. passLanguage (Whisper)
     * offers the INSTALLED variant's catalog languages, derived from the saved
     * model path's directory name the same way the load path resolves the
     * variant (unknown directory names and a missing path fall back to the
     * default variant; a variant without its own list falls back to the
     * entry-level list). languageOption (Nemotron) offers the entry's own
     * languages (its prompt-dictionary set). Everything else (Parakeet,
     * Qwen3-ASR, GigaAM, Gemma, external imports, no backend) does not
     * condition on language: the empty set, which the UI renders as a
     * disabled section.
     */
    fun offeredLanguages(modelPath: String?, entry: CatalogEntry?): Set<String> = when {
        entry == null -> emptySet()
        entry.flags.languageOption -> entry.languagesFor(entry.defaultVariant).toSet()
        entry.flags.passLanguage -> {
            entry.languagesFor(entry.variantForSavedPath(modelPath)).toSet()
        }
        else -> emptySet()
    }

    /**
     * R6: the codes the INSTALLED variant of [entry] declares it transcribes,
     * whether or not it conditions on language: the variant's own catalog
     * list, else the entry-level one (the [offeredLanguages] variant
     * derivation, without its conditioning gate). Empty means unknown.
     */
    fun declaredLanguages(modelPath: String?, entry: CatalogEntry): Set<String> =
        entry.languagesFor(entry.variantForSavedPath(modelPath)).toSet()

    /**
     * TASK-462: the override an EXTERNAL config consumes. The sentinels and
     * "" (auto/phone-unreadable) mean detection: "" (the family defaults
     * apply); a concrete pin passes through ONLY when the record's family
     * conditions on language (a pin on a transducer would be a silent lie,
     * the exact class the empty-set picker rule exists to prevent).
     */
    fun externalOverride(
        record: ExternalModelRecord,
        preference: String,
        phoneLanguage: String? = null,
    ): String =
        when {
            !conditionsOnLanguage(record) -> ""
            // Review: ALL sentinels mean detection (the untouched default is
            // "system", and PREF_PHONE resolves through the device locale
            // like the built-in arms; an unreadable locale detects too).
            isAutoDetect(preference) && preference != PREF_PHONE -> ""
            preference == PREF_PHONE -> phoneLanguage?.takeIf { it.isNotBlank() } ?: ""
            else -> preference
        }

    /**
     * TASK-462: the codes an EXTERNAL record conditions on: its own languages
     * list when the family can consume one (Whisper forced decoding,
     * SenseVoice, Canary), else the empty set (the disabled card, truthful).
     */
    fun offeredLanguagesForExternal(record: ExternalModelRecord): Set<String> =
        if (conditionsOnLanguage(record)) record.languages.toSet()
        else emptySet()

    /**
     * TASK-458: how the picker renders the stored preference against the
     * offered set. A concrete pin the active model does not support is KEPT
     * (no destructive preference writes) and shown with a note; the dropdown
     * stays usable so the user can move to a supported language or Auto.
     */
    enum class PinState { NOT_PINNED, SUPPORTED_PIN, UNSUPPORTED_PIN }

    fun pinState(
        preference: String,
        offered: Set<String>,
        phoneLanguage: String? = null,
    ): PinState {
        // TASK-547 review fix (round 2): pre-resolve the phone pin so it
        // walks the same arms as a concrete pin (one copy of the matching
        // rules). An unreadable locale is no pin (detection applies at
        // request time); a resolved code the model does not offer shows the
        // unsupported note (distil-it with an English phone must not promise
        // a pin SherpaBackend.forcedLanguage silently overrides).
        val resolved = if (preference == PREF_PHONE) phoneLanguage.orEmpty() else preference
        return when {
            isAutoDetect(preference) || resolved.isBlank() -> PinState.NOT_PINNED
            resolved in offered -> PinState.SUPPORTED_PIN
            else -> PinState.UNSUPPORTED_PIN
        }
    }

    /**
     * R6: how [target] treats a pinned [language] (the profile resolver's
     * support predicate). A model that conditions on language HONORS a
     * language it offers and finds every other one UNSUPPORTED, including
     * the empty offered set (matching [pinState], where an empty set renders
     * every pin unsupported). A model that does not condition on language
     * IGNORES the pin, unless its declared transcription languages are known
     * and exclude it: then it is UNSUPPORTED (GigaAM is Russian-only, so a
     * Hebrew pin on it is a wrong-model choice, not a no-op). An empty
     * declared set is unknown and IGNORES; so does [LanguageTarget.Opaque].
     * Codes compare on the FULL code, case-insensitively (`EN` == `en`, but
     * `en-US` != `en`): the backends' adapters require an exact catalog code
     * (Whistle detects silently on anything else), so a subtag match would
     * report HONORS for a pin the model never receives.
     */
    fun support(target: LanguageTarget, language: String): LanguageSupport {
        val (conditions, codes) = when (target) {
            is LanguageTarget.BuiltIn ->
                if (conditionsOnLanguage(target.entry)) true to target.offered else false to target.declared
            is LanguageTarget.External ->
                if (conditionsOnLanguage(target.record)) {
                    true to offeredLanguagesForExternal(target.record)
                } else {
                    false to target.record.languages.toSet()
                }
            LanguageTarget.Opaque -> return LanguageSupport.IGNORES
        }
        val listed = listsLanguage(codes, language)
        return when {
            conditions && listed -> LanguageSupport.HONORS
            conditions -> LanguageSupport.UNSUPPORTED
            codes.isEmpty() || listed -> LanguageSupport.IGNORES
            else -> LanguageSupport.UNSUPPORTED
        }
    }

    private fun listsLanguage(codes: Set<String>, language: String): Boolean {
        val wanted = language.trim()
        return wanted.isNotEmpty() && codes.any { it.trim().equals(wanted, ignoreCase = true) }
    }
}
