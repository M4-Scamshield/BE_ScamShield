-- Public chat shares the call's input sequence and job lease with STT.
create table chat_input (
    call_id varchar(64) not null,
    seq bigint not null,
    event_id varchar(64) not null,
    sender_id varchar(64) character set ascii collate ascii_bin not null,
    message_id varchar(64) character set ascii collate ascii_bin not null,
    text text not null,
    received_at datetime(6) not null,
    primary key (call_id, seq),
    unique (event_id),
    unique (call_id, sender_id, message_id)
);

alter table analysis_result
    add column url_analyses json null,
    add column call_analyzed boolean not null default true;
