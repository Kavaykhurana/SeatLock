CREATE TABLE venues (
 id bigserial PRIMARY KEY,
 name text NOT NULL,
 city text NOT NULL,
 rows_count integer NOT NULL CHECK(rows_count BETWEEN 1 AND 26),
 cols_count integer NOT NULL CHECK(cols_count BETWEEN 1 AND 100),
 owner_id bigint NOT NULL REFERENCES users
);
CREATE TABLE events (
 id bigserial PRIMARY KEY,
 title text NOT NULL,
 description text NOT NULL,
 category text NOT NULL,
 starts_at timestamptz NOT NULL,
 venue_id bigint NOT NULL REFERENCES venues,
 owner_id bigint NOT NULL REFERENCES users,
 high_demand boolean NOT NULL DEFAULT false,
 active boolean NOT NULL DEFAULT true
);
CREATE INDEX events_start ON events(starts_at);
CREATE TABLE seats (
 id bigserial PRIMARY KEY,
 event_id bigint NOT NULL REFERENCES events,
 label text NOT NULL,
 category text NOT NULL,
 price integer NOT NULL CHECK(price>0),
 UNIQUE(id,event_id),
 UNIQUE(event_id,label)
);
CREATE INDEX seats_price ON seats(event_id,price);

CREATE FUNCTION populate_seats(eid bigint, standard_price int, premium_price int) RETURNS void
LANGUAGE sql AS $$
 INSERT INTO seats(event_id,label,category,price)
 SELECT eid,chr(64+r)||c,
  CASE WHEN r<=greatest(1,v.rows_count/4) THEN 'Premium' ELSE 'Standard' END,
  CASE WHEN r<=greatest(1,v.rows_count/4) THEN premium_price ELSE standard_price END
 FROM events e JOIN venues v ON v.id=e.venue_id
 CROSS JOIN generate_series(1,v.rows_count) r CROSS JOIN generate_series(1,v.cols_count) c
 WHERE e.id=eid ORDER BY r,c
$$;

INSERT INTO users(name,email,role) VALUES('SeatLock Live','organizer@seatlock.test','ORGANIZER');
INSERT INTO venues(name,city,rows_count,cols_count,owner_id)
 SELECT v.*,u.id FROM users u CROSS JOIN (VALUES
 ('Harbour Hall','Mumbai',12,20),
 ('The Loft','Bengaluru',8,12),
 ('Studio Nine','Delhi',10,16),
 ('Capital Arena','Delhi',20,40),
 ('Form Pavilion','Hyderabad',12,18),
 ('Sunroom','Pune',8,14)
 ) v WHERE u.email='organizer@seatlock.test';
INSERT INTO events(title,description,category,starts_at,venue_id,owner_id,high_demand)
 SELECT t,d,k,date_trunc('day',now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC' + days*interval '1 day' + interval '14 hours',v.id,v.owner_id,h
 FROM (VALUES
 (1,'Midnight Frequencies','An evening of electronic music, live synths and immersive light installations by the waterfront.','Music',8,false),
 (2,'Sunday Standup','Four comics take the mic for a night of new material and crowd work.','Comedy',12,false),
 (3,'The Glass House','A family reunion unravels over dinner in this intimate two-act play.','Theatre',18,false),
 (4,'Capital Derby','The city rivals meet under floodlights for a full evening of football.','Sports',21,true),
 (5,'Tomorrow by Design','Illustrators and architects share the sketches behind their latest work.','Culture',27,false),
 (6,'Sunroom Sessions','Acoustic sets from local songwriters, followed by a live collaboration.','Music',32,false)
 ) x(vid,t,d,k,days,h) JOIN venues v ON v.id=vid ORDER BY vid;
SELECT populate_seats(id,p,p*2) FROM events JOIN (VALUES (1,999),(2,499),(3,699),(4,799),(5,599),(6,399)) a(i,p) ON id=i ORDER BY id;
