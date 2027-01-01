import {useEffect,useState} from 'react'
import {QRCodeSVG} from 'qrcode.react'
import {api,Booking,Seat,Show,User,money,useData,useAction} from './api'

const total=(seats:Seat[])=>money(seats.reduce((sum,s)=>sum+s.price,0))
// Seat labels follow the venue grid (A1 … Z100). Gaps break a run.
function blocks(seats:Seat[]){
 const runs:Seat[][]=[]
 for(const seat of seats){
  const last=runs.at(-1)?.at(-1)
  if(last && last.label[0]===seat.label[0] && Number(last.label.slice(1))+1===Number(seat.label.slice(1)))runs.at(-1)!.push(seat)
  else runs.push([seat])
 }
 return runs
}
function ranges(seats:Seat[]){
 return blocks([...seats].sort((a,b)=>a.label.localeCompare(b.label,'en',{numeric:true})))
  .map(run=>run.length===1?run[0].label:run[0].label+'–'+run.at(-1)!.label).join(', ')
}
function quickPick(available:Seat[],quantity:number){
 return blocks(available).sort((a,b)=>Number(a[0].category==='Premium')-Number(b[0].category==='Premium')||b.length-a.length)
  .flat().slice(0,quantity).map(s=>s.id)
}
type Props={rev:number;update:()=>void}
export function BookingPage({event,user,rev}:Props & {event:Show;user:User|null}){
 const seats=useData<Seat[]>('events/'+event.id+'/seats',rev)
 const choice='seat:'+event.id
 const [selected,select]=useState(()=>sessionStorage.getItem(choice)?.split(',').map(Number).slice(0,50)??[]),[key,setKey]=useState(()=>crypto.randomUUID()),[position,setPosition]=useState<number>()
 const {pending,run,error}=useAction()
 const picked=seats?.filter(s=>selected.includes(s.id)&&s.status==='AVAILABLE')??[]
 const seatIds=picked.map(s=>s.id)
 const count=picked.length
 const stale=count!==selected.length
 const change=(ids:number[])=>{
  if(!user&&ids.length)sessionStorage.setItem(choice,ids.join(','))
  else sessionStorage.removeItem(choice)
  select(ids)
  setKey(crypto.randomUUID())
 }
 const reserve=()=>run(async()=>{
  const eventId=event.id
  const bookings=count===1?[await api<Booking>('bookings',{eventId,seatId:seatIds[0],key})]
    :await api<Booking[]>('bookings/group',{eventId,seatIds,key})
  location.hash='checkout/'+(bookings[0].groupId??bookings[0].id)
 })
 useEffect(()=>{if(user)sessionStorage.removeItem(choice)},[user,choice])
 const queue=async()=>{
  const result=await api<{position:number;admitted:boolean}>('events/'+event.id+'/queue',{})
  setPosition(result.admitted?0:result.position)
 }
 useEffect(()=>{
  if(!position)return
  const timer=setInterval(()=>run(queue),5000)
  return ()=>clearInterval(timer)
 },[position,pending])
 if(!event.active)return <p>Sales paused.</p>
 if(event.highDemand&&(position!==0||error==='Join the waiting room first'))return <section className="paper stack"><h2>Waiting room</h2>
 <p>{position?'Your position is '+position+'. Keep this page open.':'Entry is first come, first served. Once admitted, you have two minutes to reserve.'}</p>
 {user?<button disabled={pending} onClick={()=>run(queue)}>{position?'Refresh position':'Join queue'}</button>:<a className="btn" href={'#auth/event/'+event.id}>Sign in to join</a>}
 {error&&<p role="alert">{error}</p>}</section>
 if(!seats)return <p role="status">Loading seats…</p>
 const available=seats.filter(s=>s.status==='AVAILABLE')
 const limit=Math.min(50,available.length)
 return <section className="paper picker">
 <div className="spread map-title"><h2>{event.category==='Film'?'Choose your seats':'Choose a seat'}</h2><small>{available.length} available</small></div>
 <div className="row legend">{[...new Set(seats.map(s=>s.category))].map(c=><span key={c} className={c}>{c} · {money(seats.find(s=>s.category===c)!.price)}</span>)}<span>Unavailable ×</span></div>
 <form className="quick stack" onSubmit={e=>{
  e.preventDefault()
  change(quickPick(available,Number(new FormData(e.currentTarget).get('quantity'))))
 }}>
 <label htmlFor="quantity">Number of seats</label>
 <div className="row"><input id="quantity" name="quantity" type="number" inputMode="numeric" required min={1} max={limit} defaultValue={limit===1?1:2} disabled={!limit||pending}/>
 <button className="outline" disabled={!limit||pending}>Select seats</button></div>
 <small>{limit?'Select up to 50. We fill adjacent Standard seats first, then Premium. You can also choose on the map.':'No seats available.'}</small>
 </form>
 <div className="scroll" tabIndex={0} aria-label="Seat map, scroll to view more seats"><div className="stage">{event.category==='Film'?'SCREEN':'STAGE'}</div>
 <div className="seats" style={{gridTemplateColumns:'repeat('+event.cols+', var(--seat))'}}>
 {seats.map(s=>{
  const chosen=seatIds.includes(s.id)
  return <button key={s.id} className={s.category} aria-label={s.label+' '+s.status}
   disabled={pending||s.status!=='AVAILABLE'||(!chosen&&count===50)} aria-pressed={chosen}
   onClick={()=>change(chosen?seatIds.filter(id=>id!==s.id):[...seatIds,s.id])}>{s.status==='AVAILABLE'?s.label:'×'}</button>
 })}</div></div>
 <div className="summary stack">
 <div className="spread"><b className="selection" aria-live="polite">{count+(count===1?' seat':' seats')+' · '+total(picked)}</b>
 <button className="plain" disabled={pending||!selected.length} onClick={()=>change([])}>Clear</button></div>
 {count>0&&<div className="labels">{ranges(picked)}</div>}
 {picked.some(s=>s.category==='Premium')&&<small>Includes {picked.filter(s=>s.category==='Premium').length} Premium</small>}
 {user?<button disabled={!count||pending||stale} onClick={reserve}>{count>1?'Reserve '+count+' seats':'Reserve seat'}</button>
 :<a className="btn" href={'#auth/event/'+event.id}>Sign in to reserve</a>}
 {stale?<div role="alert">A selected seat is no longer available. <button className="outline" onClick={()=>change(seatIds)}>Remove unavailable seats</button></div>
 :count===50&&<small>50-seat limit reached. Deselect a seat to swap it.</small>}
 {error&&<p role="alert">{error}</p>}</div></section>
}

function TicketCard({items,update}:{items:Booking[];update:()=>void}){
 const b=items[0],group=b.groupId!=null
 const admitted=items.filter(item=>item.checkedIn).length
 const [copied,copy]=useState(false)
 const [now,set]=useState(Date.now()),{run,pending,error}=useAction()
 useEffect(()=>{
  if(b.status!=='HELD')return
  const timer=setInterval(()=>set(Date.now()),1000)
  return ()=>clearInterval(timer)
 },[b.status])
 const left=Math.max(0,Math.ceil((Math.min(...items.map(item=>Date.parse(item.expiresAt)))-now)/1000))
 const submit=(action:string)=>run(async()=>{
  if(group)await api<Booking[]>('bookings/group/'+action,{ids:items.map(item=>item.id)})
  else await api('bookings/'+b.id+'/'+action,{})
  update()
  location.hash='wallet'
 })
 return <article className={group?"paper stack order":"paper spread"}><div className="stack">
 <small>{group?items.length+' seats':'#'+b.id} · {b.checkedIn?'Checked in':b.status}</small><h2>{b.title}</h2>
 {group?<div className="breakdown">
 <div className="labels">{ranges(items)}</div>
 {[...new Set(items.map(item=>item.price))].map(price=>{
  const tier=items.filter(item=>item.price===price)
  return <div key={price} className="spread"><span>{tier.length} × {money(price)}</span><span>{total(tier)}</span></div>
 })}
 <b className="spread">Total<span>{total(items)}</span></b>
 {['HELD','CONFIRMED'].includes(b.status)&&!b.checkedIn&&<small>{admitted>0 && <>{admitted} of {items.length} checked in · {items.length-admitted} remaining. </>}Guests can arrive separately using the same QR code.</small>}
 </div>:<b>Seat {b.label} · {money(b.price)}</b>}
 {b.status==='HELD'&&<><p role="timer">Time remaining {Math.floor(left/60)}:{String(left%60).padStart(2,'0')}</p>
 <small>Simulated payment only. No money will be taken.</small>
 <div className="row"><button disabled={pending||!left} onClick={()=>submit('pay')}>Pay {total(items)}</button>
 <button className="outline" disabled={pending} onClick={()=>submit('cancel')}>{group?'Release all seats':'Release seat'}</button></div></>}
 {b.status==='CONFIRMED'&&admitted===0&&<button className="outline" disabled={pending} onClick={()=>{if(confirm(group?'Cancel all '+items.length+' seats and simulate a full refund of '+total(items)+'?':'Cancel ticket and simulate a full refund?'))submit('cancel')}}>Cancel and refund</button>}
 {error&&<p role="alert">{error}</p>}</div>
 {b.token&&!b.checkedIn&&<div className="qr"><QRCodeSVG value={b.token} size={154} title="Ticket QR code"/><button className="plain" onClick={()=>run(async()=>{await navigator.clipboard.writeText(b.token!);copy(true)})}>{copied?"Copied":"Copy ticket code"}</button></div>}
 </article>
}
export function Wallet({id,rev,update}:Props & {id?:number}){
 const history=useData<Booking[]>('bookings',rev)
 if(!history)return <p role="status">Loading tickets…</p>
 const orders=new Map<number,Booking[]>()
 for(const booking of history){
  const key=booking.groupId??booking.id
  if(id!==undefined&&key!==id)continue
  if(!orders.has(key))orders.set(key,[])
  orders.get(key)!.push(booking)
 }
 return <section className="stack"><h1>{id!==undefined?'Checkout':'My tickets'}</h1>
 <div className={orders.size>1?'grid tickets':''}>{[...orders].map(([key,items])=>
  <TicketCard key={key} items={items.sort((a,b)=>a.id-b.id)} update={update}/>)}</div>
 {!orders.size&&<a href="#">No tickets here yet. Explore events →</a>}</section>
}
