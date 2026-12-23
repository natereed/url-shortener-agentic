-- A database written by the released version 1.1.0 through its API, then dumped with
-- pg_dump --inserts --no-owner. All keys, hashes and URLs are test data. Do not edit it.
--
-- PostgreSQL database dump
--


-- Dumped from database version 17.12
-- Dumped by pg_dump version 17.12

SET statement_timeout = 0;
SET lock_timeout = 0;
SET idle_in_transaction_session_timeout = 0;
SET transaction_timeout = 0;
SET client_encoding = 'UTF8';
SET standard_conforming_strings = on;
SELECT pg_catalog.set_config('search_path', '', false);
SET check_function_bodies = false;
SET xmloption = content;
SET client_min_messages = warning;
SET row_security = off;

SET default_tablespace = '';

SET default_table_access_method = heap;

--
-- Name: api_keys; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.api_keys (
    id bigint NOT NULL,
    name character varying(100) NOT NULL,
    key_hash bytea NOT NULL,
    created_at timestamp with time zone NOT NULL,
    revoked_at timestamp with time zone,
    CONSTRAINT api_keys_key_hash_check CHECK ((octet_length(key_hash) = 32))
);


--
-- Name: COLUMN api_keys.key_hash; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.api_keys.key_hash IS 'SHA-256 of the key. The key itself is never stored.';


--
-- Name: api_keys_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.api_keys ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.api_keys_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: click_events; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.click_events (
    id bigint NOT NULL,
    link_id bigint NOT NULL,
    clicked_at timestamp with time zone NOT NULL,
    referrer_host character varying(255),
    visitor_hash bigint NOT NULL
)
WITH (autovacuum_vacuum_insert_scale_factor='0.02');


--
-- Name: COLUMN click_events.referrer_host; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.click_events.referrer_host IS 'Host only, never the path or query. Null for direct clicks.';


--
-- Name: COLUMN click_events.visitor_hash; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.click_events.visitor_hash IS 'First 64 bits of a salted HMAC-SHA-256 of IP and user agent. Neither is ever stored.';


--
-- Name: click_events_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.click_events ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.click_events_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: flyway_schema_history; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.flyway_schema_history (
    installed_rank integer NOT NULL,
    version character varying(50),
    description character varying(200) NOT NULL,
    type character varying(20) NOT NULL,
    script character varying(1000) NOT NULL,
    checksum integer,
    installed_by character varying(100) NOT NULL,
    installed_on timestamp without time zone DEFAULT now() NOT NULL,
    execution_time integer NOT NULL,
    success boolean NOT NULL
);


--
-- Name: idempotency_keys; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.idempotency_keys (
    api_key_id bigint NOT NULL,
    idempotency_key character varying(255) NOT NULL,
    request_hash bytea NOT NULL,
    response_status smallint NOT NULL,
    response_body text NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    idle_expiry_days smallint,
    idle_expiry_days_valid_for timestamp with time zone,
    CONSTRAINT idempotency_keys_request_hash_check CHECK ((octet_length(request_hash) = 32)),
    CONSTRAINT idempotency_keys_response_status_check CHECK ((response_status = ANY (ARRAY[200, 201])))
);


--
-- Name: COLUMN idempotency_keys.idle_expiry_days; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.idempotency_keys.idle_expiry_days IS 'The submitted idleExpiryDays, or 0 for none. Only counts if idle_expiry_days_valid_for equals expires_at.';


--
-- Name: COLUMN idempotency_keys.idle_expiry_days_valid_for; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.idempotency_keys.idle_expiry_days_valid_for IS 'The expires_at of the record that idle_expiry_days belongs to. Version 1.0 sets neither column, but changes expires_at when it replaces an expired record, so a value left over from that record does not count.';


--
-- Name: link_code_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE public.link_code_seq
    START WITH 238328
    INCREMENT BY 1
    MINVALUE 238328
    NO MAXVALUE
    CACHE 1;


--
-- Name: links; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.links (
    id bigint NOT NULL,
    code character varying(32) NOT NULL COLLATE pg_catalog."C",
    api_key_id bigint NOT NULL,
    url character varying(2048) NOT NULL,
    normalized_url_hash bytea NOT NULL,
    custom_alias boolean NOT NULL,
    created_at timestamp with time zone NOT NULL,
    expires_at timestamp with time zone,
    deleted_at timestamp with time zone,
    idle_expiry_days smallint,
    last_visited_at timestamp with time zone,
    CONSTRAINT links_code_format CHECK (((code)::text ~ '^[A-Za-z0-9_-]{3,32}$'::text)),
    CONSTRAINT links_normalized_url_hash_check CHECK ((octet_length(normalized_url_hash) = 32))
);


--
-- Name: COLUMN links.idle_expiry_days; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.links.idle_expiry_days IS 'Periods of 24 hours without a visit after which the link expires. Null for no idle expiry.';


--
-- Name: COLUMN links.last_visited_at; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.links.last_visited_at IS 'The latest stored visit. Kept only for links with idle expiry; null before the first visit.';


--
-- Name: links_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.links ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.links_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Data for Name: api_keys; Type: TABLE DATA; Schema: public; Owner: -
--

INSERT INTO public.api_keys OVERRIDING SYSTEM VALUE VALUES (3, 'former', '\x6161f6ca6d278de7ebdb5764b677c487d3bfbe928af7f2f2f5bd8f6ec2ecf992', '2026-12-23 20:49:30.953214+00', '2026-12-23 20:49:43.135383+00');
INSERT INTO public.api_keys OVERRIDING SYSTEM VALUE VALUES (1, 'alice', '\x5afc191d300454cfeb68607885effbc50b2f5acf0c4fdd6dbab253cb109692fd', '2026-12-23 20:49:30.953214+00', NULL);
INSERT INTO public.api_keys OVERRIDING SYSTEM VALUE VALUES (2, 'bob', '\xd5ffd11d1f2ee41635fdbe6c33c9bbb1f8dfd2d359a46af8662ec5bd4a1b7b85', '2026-12-23 20:49:30.953214+00', NULL);


--
-- Data for Name: click_events; Type: TABLE DATA; Schema: public; Owner: -
--

INSERT INTO public.click_events OVERRIDING SYSTEM VALUE VALUES (1, 1, '2026-12-23 20:49:35.982309+00', 'news.example', -682322240640934756);
INSERT INTO public.click_events OVERRIDING SYSTEM VALUE VALUES (2, 1, '2026-12-23 20:49:36.009648+00', 'news.example', -682322240640934756);
INSERT INTO public.click_events OVERRIDING SYSTEM VALUE VALUES (3, 2, '2026-12-23 20:49:36.03255+00', 'news.example', -682322240640934756);
INSERT INTO public.click_events OVERRIDING SYSTEM VALUE VALUES (4, 8, '2026-12-23 20:49:36.054829+00', 'news.example', -682322240640934756);
INSERT INTO public.click_events OVERRIDING SYSTEM VALUE VALUES (5, 3, '2026-12-23 20:49:36.080395+00', 'news.example', -682322240640934756);


--
-- Data for Name: flyway_schema_history; Type: TABLE DATA; Schema: public; Owner: -
--

INSERT INTO public.flyway_schema_history VALUES (1, '1', 'create api keys', 'SQL', 'V1__create_api_keys.sql', -619526264, 'test', '2026-12-23 14:49:29.604561', 21, true);
INSERT INTO public.flyway_schema_history VALUES (2, '2', 'create links', 'SQL', 'V2__create_links.sql', -490042585, 'test', '2026-12-23 14:49:29.65725', 19, true);
INSERT INTO public.flyway_schema_history VALUES (3, '3', 'create idempotency keys', 'SQL', 'V3__create_idempotency_keys.sql', 1172931641, 'test', '2026-12-23 14:49:29.698917', 17, true);
INSERT INTO public.flyway_schema_history VALUES (4, '4', 'create click events', 'SQL', 'V4__create_click_events.sql', 193040801, 'test', '2026-12-23 14:49:29.736816', 14, true);
INSERT INTO public.flyway_schema_history VALUES (5, '5', 'index link fragments', 'SQL', 'V5__index_link_fragments.sql', 573438407, 'test', '2026-12-23 14:49:29.768368', 8, true);
INSERT INTO public.flyway_schema_history VALUES (6, '6', 'add idle expiry', 'SQL', 'V6__add_idle_expiry.sql', -1614942952, 'test', '2026-12-23 14:49:29.792135', 16, true);


--
-- Data for Name: idempotency_keys; Type: TABLE DATA; Schema: public; Owner: -
--

INSERT INTO public.idempotency_keys VALUES (1, 'released-retry', '\xfa9e13c57363eb112f3ecfc1db6a6593f84b4775b50652742977bf64b9965422', 201, '{"code":"1009","shortUrl":"https://sho.rt/1009","url":"https://docs.example/retried","createdAt":"2026-12-23T20:49:31.904601Z","expiresAt":null}', '2026-12-24 20:49:31.904601+00', 0, '2026-12-24 20:49:31.904601+00');


--
-- Data for Name: links; Type: TABLE DATA; Schema: public; Owner: -
--

INSERT INTO public.links OVERRIDING SYSTEM VALUE VALUES (1, '1000', 1, 'https://docs.example/guide#install', '\xdc3314f69861c066b51a31096b38dafd17614697f8cea7fbbfc6f57f892684e4', false, '2026-12-23 20:49:31.558562+00', NULL, NULL, NULL, NULL);
INSERT INTO public.links OVERRIDING SYSTEM VALUE VALUES (2, '1001', 1, 'https://docs.example/plain', '\xa9213748301911c6072c14f36d5df0122e0a9fe50e17e3f5e6f473d065254762', false, '2026-12-23 20:49:31.614848+00', NULL, NULL, NULL, NULL);
INSERT INTO public.links OVERRIDING SYSTEM VALUE VALUES (3, 'released-alias', 1, 'https://docs.example/aliased', '\x5ec927bd89aceb46a420116d67729f0363076370b39fab040e2951ef266aa1b3', true, '2026-12-23 20:49:31.647276+00', NULL, NULL, NULL, NULL);
INSERT INTO public.links OVERRIDING SYSTEM VALUE VALUES (4, '1002', 1, 'https://docs.example/fixed', '\x99c61d450bbef327a5e441dd7c22ea6ae2b7acd41a0ef447194c260c7fe1d1fc', false, '2026-12-23 20:49:31.676333+00', '2100-01-01 00:00:00+00', NULL, NULL, NULL);
INSERT INTO public.links OVERRIDING SYSTEM VALUE VALUES (5, '1003', 1, 'https://docs.example/expired', '\x08a7f315cb67801492b80df2e5aacb9df390e2ce854b36efaa11ef4f1531b727', false, '2026-12-23 20:49:31.719243+00', '2026-12-23 20:49:34+00', NULL, NULL, NULL);
INSERT INTO public.links OVERRIDING SYSTEM VALUE VALUES (7, '1005', 1, 'https://docs.example/idle', '\x320ef66bce42e4dce1fcc66589cbb81ff8103ab64c9fab8788be9b5991ee051d', false, '2026-12-23 20:49:31.784584+00', NULL, NULL, 30, NULL);
INSERT INTO public.links OVERRIDING SYSTEM VALUE VALUES (9, '1007', 2, 'https://docs.example/plain', '\xa9213748301911c6072c14f36d5df0122e0a9fe50e17e3f5e6f473d065254762', false, '2026-12-23 20:49:31.846551+00', NULL, NULL, NULL, NULL);
INSERT INTO public.links OVERRIDING SYSTEM VALUE VALUES (10, '1008', 3, 'https://docs.example/former', '\x5fafe674896572d9b4b14030bb1d74b688cd16389af49f9f02a2e1b364205053', false, '2026-12-23 20:49:31.876048+00', NULL, NULL, NULL, NULL);
INSERT INTO public.links OVERRIDING SYSTEM VALUE VALUES (11, '1009', 1, 'https://docs.example/retried', '\xe8945909d4c54bc316b01275d276c6948f81420f02b551fd5cda871380539b45', false, '2026-12-23 20:49:31.904601+00', NULL, NULL, NULL, NULL);
INSERT INTO public.links OVERRIDING SYSTEM VALUE VALUES (6, '1004', 1, 'https://docs.example/deleted', '\x60ba1f21832483214f8d8564b324fdfe017280cd1a4b3382bd53c061bc776296', false, '2026-12-23 20:49:31.752494+00', NULL, '2026-12-23 20:49:31.942522+00', NULL, NULL);
INSERT INTO public.links OVERRIDING SYSTEM VALUE VALUES (8, '1006', 1, 'https://docs.example/visited', '\xca1740158d7eb9447c724dd184dea1fbec998b04862948887ace247318bd37a7', false, '2026-12-23 20:49:31.816211+00', NULL, NULL, 30, '2026-12-23 20:49:36.054829+00');


--
-- Name: api_keys_id_seq; Type: SEQUENCE SET; Schema: public; Owner: -
--

SELECT pg_catalog.setval('public.api_keys_id_seq', 5, true);


--
-- Name: click_events_id_seq; Type: SEQUENCE SET; Schema: public; Owner: -
--

SELECT pg_catalog.setval('public.click_events_id_seq', 5, true);


--
-- Name: link_code_seq; Type: SEQUENCE SET; Schema: public; Owner: -
--

SELECT pg_catalog.setval('public.link_code_seq', 238337, true);


--
-- Name: links_id_seq; Type: SEQUENCE SET; Schema: public; Owner: -
--

SELECT pg_catalog.setval('public.links_id_seq', 11, true);


--
-- Name: api_keys api_keys_key_hash_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.api_keys
    ADD CONSTRAINT api_keys_key_hash_key UNIQUE (key_hash);


--
-- Name: api_keys api_keys_name_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.api_keys
    ADD CONSTRAINT api_keys_name_key UNIQUE (name);


--
-- Name: api_keys api_keys_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.api_keys
    ADD CONSTRAINT api_keys_pkey PRIMARY KEY (id);


--
-- Name: click_events click_events_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.click_events
    ADD CONSTRAINT click_events_pkey PRIMARY KEY (id);


--
-- Name: flyway_schema_history flyway_schema_history_pk; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.flyway_schema_history
    ADD CONSTRAINT flyway_schema_history_pk PRIMARY KEY (installed_rank);


--
-- Name: idempotency_keys idempotency_keys_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.idempotency_keys
    ADD CONSTRAINT idempotency_keys_pkey PRIMARY KEY (api_key_id, idempotency_key);


--
-- Name: links links_code_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.links
    ADD CONSTRAINT links_code_key UNIQUE (code);


--
-- Name: links links_idle_expiry_days_range; Type: CHECK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE public.links
    ADD CONSTRAINT links_idle_expiry_days_range CHECK (((idle_expiry_days >= 1) AND (idle_expiry_days <= 365))) NOT VALID;


--
-- Name: links links_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.links
    ADD CONSTRAINT links_pkey PRIMARY KEY (id);


--
-- Name: click_events_stats_idx; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX click_events_stats_idx ON public.click_events USING btree (link_id, clicked_at) INCLUDE (referrer_host, visitor_hash);


--
-- Name: flyway_schema_history_s_idx; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX flyway_schema_history_s_idx ON public.flyway_schema_history USING btree (success);


--
-- Name: idempotency_keys_expires_at_idx; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idempotency_keys_expires_at_idx ON public.idempotency_keys USING btree (expires_at);


--
-- Name: links_dedupe_fragment_idx; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX links_dedupe_fragment_idx ON public.links USING btree (api_key_id, normalized_url_hash, (
CASE
    WHEN (strpos((url)::text, '#'::text) > 0) THEN substr((url)::text, strpos((url)::text, '#'::text))
    ELSE ''::text
END) COLLATE "C", id) WHERE ((NOT custom_alias) AND (deleted_at IS NULL));


--
-- Name: links_dedupe_idx; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX links_dedupe_idx ON public.links USING btree (api_key_id, normalized_url_hash) WHERE ((NOT custom_alias) AND (deleted_at IS NULL));


--
-- Name: click_events click_events_link_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.click_events
    ADD CONSTRAINT click_events_link_id_fkey FOREIGN KEY (link_id) REFERENCES public.links(id);


--
-- Name: idempotency_keys idempotency_keys_api_key_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.idempotency_keys
    ADD CONSTRAINT idempotency_keys_api_key_id_fkey FOREIGN KEY (api_key_id) REFERENCES public.api_keys(id);


--
-- Name: links links_api_key_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.links
    ADD CONSTRAINT links_api_key_id_fkey FOREIGN KEY (api_key_id) REFERENCES public.api_keys(id);


--
-- PostgreSQL database dump complete
--


