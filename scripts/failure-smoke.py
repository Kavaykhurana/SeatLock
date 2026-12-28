"""Run only against the disposable seatlock-audit stack on localhost:38080.
This script stops its Redis/Kafka containers and installs a temporary rollback trigger.
"""
import urllib.request,urllib.error,json,http.cookiejar,subprocess,time,threading
base='http://localhost:38080'
jar=http.cookiejar.CookieJar(); client=urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
def req(path,data=None):
 r=urllib.request.Request(base+path,data=json.dumps(data).encode() if data is not None else None,headers={'Content-Type':'application/json','X-Requested-With':'SeatLock'})
 try:
  with client.open(r,timeout=15) as x:
   raw=x.read()
   try:value=json.loads(raw)
   except json.JSONDecodeError:value=raw.decode()
   if isinstance(value,dict): value.pop('token',None)
   return x.status,value
 except urllib.error.HTTPError as x:return x.code,x.read().decode()
def docker(*a,input=None):return subprocess.check_output(['docker',*a],input=input,text=True).strip()
def sql(q):return docker('exec','-i','seatlock-audit-postgres-1','psql','-U','seatlock','-Atc',q)
print('register',req('/api/auth/register',{'name':'Infra QA','email':f'infra-{time.time_ns()}@example.com','password':'InfraQa!23456789'})[0])
event=next(x for x in req('/api/events')[1] if x['active'] and not x['highDemand']); eid=event['id']
seats=[s['id'] for s in req(f'/api/events/{eid}/seats')[1] if s['status']=='AVAILABLE']
def hold(n):return req('/api/bookings',{'eventId':eid,'seatId':seats[n],'key':f'infra-{n}'})
print('health',req('/readyz'))
for path in ['/v3/api-docs','/swagger-ui/index.html']:
 print('openapi',path,req(path)[0])
for url in ['http://localhost:39090/api/v1/targets','http://localhost:33000/api/health']:
 with urllib.request.urlopen(url) as r:
  data=json.load(r);print('monitor',url,data)
sse=[]
def stream():
 try:
  with client.open(base+'/api/stream',timeout=15) as r:
   sse.append((r.status,r.headers.get('Content-Type'),r.readline().decode().strip()))
 except Exception as e:sse.append(str(e))
t=threading.Thread(target=stream);t.start();time.sleep(1)
print('hold healthy',hold(0));t.join(17);print('sse',sse)
docker('stop','seatlock-audit-redis-1')
try:
 start=time.monotonic();a=hold(1);b=hold(1);print('redis-down holds',a,b,'elapsed',time.monotonic()-start,'ready',req('/readyz'))
finally:docker('start','seatlock-audit-redis-1')
docker('stop','seatlock-audit-kafka-1')
try:
 a=hold(2);print('kafka-down hold',a)
 if a[0]==200:print('kafka-down pay',req(f'/api/bookings/{a[1]["id"]}/pay',{}))
 time.sleep(8);print('kafka pending',sql('select count(*) from outbox where published_at is null'))
finally:docker('start','seatlock-audit-kafka-1')
for i in range(80):
 pending=sql('select count(*) from outbox o left join notifications n using(id) where o.booking_id is not null and (o.published_at is null or n.id is null)')
 if pending=='0':break
 time.sleep(1)
print('recovered pending',pending,'seconds',i)
print('projection before',sql('select count(*) from notifications'),sql('select sum(total) from event_counts'))
key=sql('select min(id) from outbox where booking_id is not null')
print('duplicate publish',docker('exec','-i','seatlock-audit-kafka-1','/opt/kafka/bin/kafka-console-producer.sh','--bootstrap-server','kafka:9092','--topic','seatlock.events',input=f'{key}\n{key}\n{key}\n'))
time.sleep(3)
print('projection after',sql('select count(*) from notifications'),sql('select sum(total) from event_counts'))
print('oversold',sql("select count(*) from (select seat_id from bookings where status in ('HELD','CONFIRMED') group by seat_id having count(*)>1) x"))
# Force the shared booking+outbox transaction to abort after INSERT bookings.
print('rollback setup',sql("CREATE FUNCTION qa_fail_emit() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'QA rollback'; END $$; CREATE TRIGGER qa_fail_emit BEFORE INSERT ON outbox FOR EACH ROW EXECUTE FUNCTION qa_fail_emit();"))
try:
 before=sql('select count(*) from bookings');print('forced failure',hold(3)[0]);after=sql('select count(*) from bookings');print('rollback bookings',before,after)
 assert before==after, 'Rollback left an inventory change'
finally:
 print('rollback teardown',sql('DROP TRIGGER qa_fail_emit ON outbox; DROP FUNCTION qa_fail_emit();'))
print('rollback retry',hold(3)[0])
