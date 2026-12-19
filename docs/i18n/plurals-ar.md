# Plural rules for values-ar

Extracted from values/strings.xml (1290 strings, 36 plural keys).

CLDR cardinal categories for ar: **zero, one, two, few, many, other**

Every plural key in the package must supply exactly these quantities:

- `logs_entries_deleted`: `zero`, `one`, `two`, `few`, `many`, `other`
- `logs_delete_selected_confirm`: `zero`, `one`, `two`, `few`, `many`, `other`
- `logs_entries_skipped_processing`: `zero`, `one`, `two`, `few`, `many`, `other`
- `settings_search_matches`: `zero`, `one`, `two`, `few`, `many`, `other`
- `transcription_partial`: `zero`, `one`, `two`, `few`, `many`, `other`
- `queued_count`: `zero`, `one`, `two`, `few`, `many`, `other`
- `timeout_minutes`: `zero`, `one`, `two`, `few`, `many`, `other`
- `performance_stats_samples_count`: `zero`, `one`, `two`, `few`, `many`, `other`
- `interrupted_runs_text`: `zero`, `one`, `two`, `few`, `many`, `other`
- `session_paused_remaining_minutes`: `zero`, `one`, `two`, `few`, `many`, `other`
- `session_paused_notification_count`: `zero`, `one`, `two`, `few`, `many`, `other`
- `interrupted_runs_oom_text`: `zero`, `one`, `two`, `few`, `many`, `other`
- `model_info_languages_count`: `zero`, `one`, `two`, `few`, `many`, `other`
- `model_info_max_audio_seconds`: `zero`, `one`, `two`, `few`, `many`, `other`
- `external_import_ambiguous_sherpa_subtree`: `zero`, `one`, `two`, `few`, `many`, `other`
- `conversation_group_count`: `zero`, `one`, `two`, `few`, `many`, `other`
- `subtitle_import_skipped_cues`: `zero`, `one`, `two`, `few`, `many`, `other`
- `folder_watch_transcribe_existing`: `zero`, `one`, `two`, `few`, `many`, `other`
- `folder_watch_period_value`: `zero`, `one`, `two`, `few`, `many`, `other`
- `folder_watch_refused_files`: `zero`, `one`, `two`, `few`, `many`, `other`
- `catchup_digest_text`: `zero`, `one`, `two`, `few`, `many`, `other`
- `bulk_redo_title`: `zero`, `one`, `two`, `few`, `many`, `other`
- `bulk_redo_summary_ready`: `zero`, `one`, `two`, `few`, `many`, `other`
- `bulk_redo_skip_not_audio`: `zero`, `one`, `two`, `few`, `many`, `other`
- `bulk_redo_skip_in_flight`: `zero`, `one`, `two`, `few`, `many`, `other`
- `bulk_redo_skip_file_gone`: `zero`, `one`, `two`, `few`, `many`, `other`
- `bulk_redo_skip_folder_unavailable`: `zero`, `one`, `two`, `few`, `many`, `other`
- `bulk_redo_skip_not_found_in_folder`: `zero`, `one`, `two`, `few`, `many`, `other`
- `bulk_redo_skip_ambiguous`: `zero`, `one`, `two`, `few`, `many`, `other`
- `bulk_redo_long`: `zero`, `one`, `two`, `few`, `many`, `other`
- `bulk_redo_queued`: `zero`, `one`, `two`, `few`, `many`, `other`
- `bulk_redo_failed_to_start`: `zero`, `one`, `two`, `few`, `many`, `other`
- `bulk_redo_deferred`: `zero`, `one`, `two`, `few`, `many`, `other`
- `bulk_redo_not_started`: `zero`, `one`, `two`, `few`, `many`, `other`
- `scope_redo_offer_rule`: `zero`, `one`, `two`, `few`, `many`, `other`
- `scope_redo_offer_new_setting`: `zero`, `one`, `two`, `few`, `many`, `other`

Lint traps that can bite THIS locale:

- ar demands ALL SIX categories; a missing one fails MissingQuantity
- ar (like iw) MUST provide a 'two' form or MissingQuantity fails
