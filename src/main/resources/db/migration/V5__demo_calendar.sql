-- Only catalog fixtures owned by the original demo organizer participate.
DO $$
DECLARE
  host_id bigint;
  buyer bigint;
  venue bigint;
  show_id bigint;
  item record;
BEGIN
  SELECT id INTO STRICT host_id FROM users WHERE email='organizer@seatlock.test';
  INSERT INTO users(name,email) VALUES ('Demo ticket allocation','allocation@seatlock.test') RETURNING id INTO buyer;
  FOR item IN SELECT * FROM (VALUES
    ('Blue Hour Quartet','Music','Brass Room','Kolkata',7,12,10,15,899,'A trumpet-led quartet plays two sets of modern jazz. Doors open at 8 pm, with a short interval between sets.'),
    ('Baseline Finals','Sports','East Court','Chennai',16,26,14,12,649,'Two city basketball clubs meet for the season finale. Stay after the fourth quarter for the trophy ceremony.'),
    ('Letters in Motion','Dance','Lotus Auditorium','Bengaluru',11,16,16,13,549,'A contemporary dance ensemble turns a collection of handwritten letters into six short pieces. Running time 75 minutes.'),
    ('After the Credits','Film','Lakeview Cinema','Pune',9,18,22,14,349,'Three independent short films followed by a conversation with the filmmakers. English subtitles throughout.'),
    ('The Reading Room','Culture','Paper Lantern','Jaipur',5,10,25,5,299,'A morning of new fiction, readings and audience questions. Bring a favourite book for the closing exchange.'),
    ('Wild India on Film','Film','Cedar Hall','Kochi',8,14,30,11,449,'Explore forest habitats through a feature documentary and a live discussion about recording wildlife in the field.'),
    ('Prism Festival','Music','North Grounds','Delhi',20,32,36,12,1499,'An outdoor evening of electronic sets and light projections. Gates open one hour before the first act.'),
    ('The Pitch Workshop','Workshops','Foundry Studio','Hyderabad',4,8,40,4,1199,'Build a three-minute product pitch in small groups. Bring a laptop and a project idea for live feedback.'),
    ('Confetti Club','Music','Bay Arena','Mumbai',14,24,45,14,1299,'Three indie pop acts share one stage for a two-hour finale by the bay. Doors open at 6:30 pm.')
  ) AS shows(title,category,hall,city,r,c,days,hour_utc,price,description)
  LOOP
    INSERT INTO venues(name,city,rows_count,cols_count,owner_id)
      VALUES(item.hall,item.city,item.r,item.c,host_id) RETURNING id INTO venue;
    INSERT INTO events(title,description,category,starts_at,venue_id,owner_id,high_demand)
      VALUES(item.title,item.description,item.category,
        (date_trunc('day',now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC') + make_interval(days=>item.days,hours=>item.hour_utc),
        venue,host_id,item.title='Prism Festival') RETURNING id INTO show_id;
    PERFORM populate_seats(show_id,item.price,item.price*2);
    INSERT INTO bookings(user_id,event_id,seat_id,request_key,status,expires_at)
      SELECT buyer,show_id,id,'demo-'||id,'CONFIRMED',now()
      FROM seats WHERE event_id=show_id AND (id*37%101)<(20+item.days%7*9);
  END LOOP;
  INSERT INTO bookings(user_id,event_id,seat_id,request_key,status,expires_at)
    SELECT buyer,s.event_id,s.id,'demo-'||s.id,'CONFIRMED',now()
    FROM seats s JOIN events e ON e.id=s.event_id
    WHERE e.owner_id=host_id AND e.id BETWEEN 1 AND 6 AND s.label NOT LIKE 'A%'
      AND (s.id*37%101)<(15+e.id*7)
      AND NOT EXISTS (SELECT FROM bookings b WHERE b.seat_id=s.id)
    ON CONFLICT DO NOTHING;
END $$;
