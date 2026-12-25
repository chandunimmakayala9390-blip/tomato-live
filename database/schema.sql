-- PostgreSQL 17. Run once in an empty database with the public schema.
-- Schema only. Use psql -X -v ON_ERROR_STOP=1 -1 -f database/schema.sql

CREATE TABLE public.customers (
    id bigint NOT NULL,
    user_id bigint NOT NULL,
    phone character varying(20)
);

ALTER TABLE public.customers ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.customers_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);

CREATE TABLE public.order_items (
    id bigint NOT NULL,
    order_id bigint NOT NULL,
    item_name character varying(150) NOT NULL,
    quantity integer NOT NULL,
    unit_price numeric(12,2) NOT NULL,
    CONSTRAINT chk_order_items_price CHECK ((unit_price >= (0)::numeric)),
    CONSTRAINT chk_order_items_quantity CHECK ((quantity > 0))
);

ALTER TABLE public.order_items ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.order_items_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);

CREATE TABLE public.orders (
    id bigint NOT NULL,
    customer_id bigint NOT NULL,
    restaurant_id bigint NOT NULL,
    status character varying(30) NOT NULL,
    total numeric(12,2) NOT NULL,
    delivery_address text NOT NULL,
    delivery_latitude double precision NOT NULL,
    delivery_longitude double precision NOT NULL,
    idempotency_key character varying(255) NOT NULL,
    request_hash character varying(64) NOT NULL,
    created_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    CONSTRAINT chk_orders_status CHECK (((status)::text = ANY ((ARRAY['PLACED'::character varying, 'ACCEPTED'::character varying, 'READY'::character varying, 'PICKED_UP'::character varying, 'DELIVERED'::character varying, 'CANCELLED'::character varying])::text[]))),
    CONSTRAINT chk_orders_total CHECK ((total >= (0)::numeric))
);

ALTER TABLE public.orders ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.orders_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);

CREATE TABLE public.payment_webhook_events (
    provider_event_id character varying(255) NOT NULL,
    order_id bigint NOT NULL,
    event_type character varying(50) NOT NULL
);

CREATE TABLE public.payments (
    order_id bigint NOT NULL,
    amount numeric(12,2) NOT NULL,
    status character varying(20) NOT NULL,
    CONSTRAINT chk_payments_amount CHECK ((amount >= (0)::numeric)),
    CONSTRAINT chk_payments_status CHECK (((status)::text = ANY ((ARRAY['PENDING'::character varying, 'SUCCEEDED'::character varying, 'FAILED'::character varying])::text[])))
);

CREATE TABLE public.restaurants (
    id bigint NOT NULL,
    user_id bigint NOT NULL,
    name character varying(150) NOT NULL,
    latitude double precision NOT NULL,
    longitude double precision NOT NULL
);

ALTER TABLE public.restaurants ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.restaurants_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);

CREATE TABLE public.rider_offers (
    offer_id bigint NOT NULL,
    order_id bigint NOT NULL,
    rider_id bigint NOT NULL,
    status character varying(20) NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    CONSTRAINT chk_rider_offers_status CHECK (((status)::text = ANY ((ARRAY['PENDING'::character varying, 'ACCEPTED'::character varying, 'REJECTED'::character varying, 'EXPIRED'::character varying, 'COMPLETED'::character varying, 'CANCELLED'::character varying])::text[])))
);

ALTER TABLE public.rider_offers ALTER COLUMN offer_id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.rider_offers_offer_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);

CREATE TABLE public.riders (
    id bigint NOT NULL,
    user_id bigint NOT NULL,
    capacity integer NOT NULL,
    CONSTRAINT chk_riders_capacity CHECK ((capacity > 0))
);

ALTER TABLE public.riders ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.riders_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);

CREATE TABLE public.users (
    id bigint NOT NULL,
    name character varying(100) NOT NULL,
    email character varying(255) NOT NULL,
    password_hash character varying(255) NOT NULL,
    role character varying(20) NOT NULL,
    CONSTRAINT chk_users_role CHECK (((role)::text = ANY ((ARRAY['CUSTOMER'::character varying, 'RESTAURANT'::character varying, 'RIDER'::character varying, 'ADMIN'::character varying])::text[])))
);

ALTER TABLE public.users ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.users_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);

ALTER TABLE ONLY public.customers
    ADD CONSTRAINT customers_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.customers
    ADD CONSTRAINT customers_user_id_key UNIQUE (user_id);

ALTER TABLE ONLY public.order_items
    ADD CONSTRAINT order_items_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.orders
    ADD CONSTRAINT orders_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.payment_webhook_events
    ADD CONSTRAINT payment_webhook_events_pkey PRIMARY KEY (provider_event_id);

ALTER TABLE ONLY public.payments
    ADD CONSTRAINT payments_pkey PRIMARY KEY (order_id);

ALTER TABLE ONLY public.restaurants
    ADD CONSTRAINT restaurants_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.restaurants
    ADD CONSTRAINT restaurants_user_id_key UNIQUE (user_id);

ALTER TABLE ONLY public.rider_offers
    ADD CONSTRAINT rider_offers_pkey PRIMARY KEY (offer_id);

ALTER TABLE ONLY public.riders
    ADD CONSTRAINT riders_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.riders
    ADD CONSTRAINT riders_user_id_key UNIQUE (user_id);

ALTER TABLE ONLY public.orders
    ADD CONSTRAINT uq_customer_idempotency UNIQUE (customer_id, idempotency_key);

ALTER TABLE ONLY public.users
    ADD CONSTRAINT users_email_key UNIQUE (email);

ALTER TABLE ONLY public.users
    ADD CONSTRAINT users_pkey PRIMARY KEY (id);

CREATE INDEX idx_orders_customer ON public.orders USING btree (customer_id);

CREATE INDEX idx_orders_restaurant ON public.orders USING btree (restaurant_id);

CREATE INDEX idx_rider_offers_rider_status ON public.rider_offers USING btree (rider_id, status);

CREATE UNIQUE INDEX uq_one_assignment_per_order ON public.rider_offers USING btree (order_id) WHERE ((status)::text = ANY ((ARRAY['ACCEPTED'::character varying, 'COMPLETED'::character varying])::text[]));

CREATE UNIQUE INDEX uq_one_pending_offer_per_order ON public.rider_offers USING btree (order_id) WHERE ((status)::text = 'PENDING'::text);

ALTER TABLE ONLY public.customers
    ADD CONSTRAINT fk_customers_user FOREIGN KEY (user_id) REFERENCES public.users(id);

ALTER TABLE ONLY public.order_items
    ADD CONSTRAINT fk_order_items_order FOREIGN KEY (order_id) REFERENCES public.orders(id);

ALTER TABLE ONLY public.orders
    ADD CONSTRAINT fk_orders_customer FOREIGN KEY (customer_id) REFERENCES public.customers(id);

ALTER TABLE ONLY public.orders
    ADD CONSTRAINT fk_orders_restaurant FOREIGN KEY (restaurant_id) REFERENCES public.restaurants(id);

ALTER TABLE ONLY public.payments
    ADD CONSTRAINT fk_payments_order FOREIGN KEY (order_id) REFERENCES public.orders(id);

ALTER TABLE ONLY public.restaurants
    ADD CONSTRAINT fk_restaurants_user FOREIGN KEY (user_id) REFERENCES public.users(id);

ALTER TABLE ONLY public.rider_offers
    ADD CONSTRAINT fk_rider_offers_order FOREIGN KEY (order_id) REFERENCES public.orders(id);

ALTER TABLE ONLY public.rider_offers
    ADD CONSTRAINT fk_rider_offers_rider FOREIGN KEY (rider_id) REFERENCES public.riders(id);

ALTER TABLE ONLY public.riders
    ADD CONSTRAINT fk_riders_user FOREIGN KEY (user_id) REFERENCES public.users(id);

ALTER TABLE ONLY public.payment_webhook_events
    ADD CONSTRAINT fk_webhook_events_order FOREIGN KEY (order_id) REFERENCES public.orders(id);
