-- Chat account/phone lookups, kept apart from the call score like url_analyses.
alter table analysis_result
    add column lookup_analyses json null;
