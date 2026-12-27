import {useEffect,useState} from 'react'
import {QRCodeSVG} from 'qrcode.react'
import {api,Booking,Seat,Show,User,money,useData,useAction} from './api'

type Props={rev:number;update:()=>void}
export function BookingPage({event,user,rev}:Props & {event:Show;user:User|null}){
 const seats=useData<Seat[]>('events/'+event.id+'/seats',rev)
 const choice='seat:'+event.id
 const [selected,select]=useState(()=>Number(sessionStorage.getItem(choice))),[key,setKey]=useState(()=>crypto.randomUUID()),[position,setPosition]=useState<number>()
 const {pending,run,error}=useAction()
 const seat=seats?.find(s=>s.id===selected&&s.status==='AVAILABLE')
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
 return <section className="paper stack"><div className="spread"><h2>Choose a seat</h2><small>{seats?.filter(s=>s.status==='AVAILABLE').length} available</small></div>
 <div className="row legend">{[...new Set(seats?.map(s=>s.category))].map(c=><span key={c} className={c}>{c} · {money(seats!.find(s=>s.category===c)!.price)}</span>)}<span>Unavailable ×</span></div>
 <div className="scroll" tabIndex={0} aria-label="Seat map, scroll to view more seats"><div className="stage">STAGE</div>
 <div className="seats" style={{gridTemplateColumns:'repeat('+event.cols+', 38px)'}}>
 {seats?.map(s=><button key={s.id} className={s.category} aria-label={s.label+' '+s.status} disabled={s.status!=='AVAILABLE'} aria-pressed={s.id===seat?.id} onClick={()=>{if(!user)sessionStorage.setItem(choice,String(s.id));select(s.id);setKey(crypto.randomUUID())}}>{s.status==='AVAILABLE'?s.label:'×'}</button>)}</div></div>
 <div className="spread"><b>{seat?seat.label+' · '+money(seat.price):'Select one available seat'}</b>
 {user?<button disabled={!seat||pending} onClick={()=>run(async()=>{
 const b=await api<Booking>('bookings',{eventId:event.id,seatId:seat!.id,key})
 location.hash='checkout/'+b.id
 })}>Reserve seat</button>:<a className="btn" href={'#auth/event/'+event.id}>Sign in to reserve</a>}</div>
 {error&&<p role="alert">{error}</p>}</section>
}

function TicketCard({b,update}:{b:Booking;update:()=>void}){
 const [copied,copy]=useState(false)
 const [now,set]=useState(Date.now()),{run,pending,error}=useAction()
 useEffect(()=>{
  if(b.status!=='HELD')return
  const timer=setInterval(()=>set(Date.now()),1000)
  return ()=>clearInterval(timer)
 },[b.status])
 const left=Math.max(0,Math.ceil((Date.parse(b.expiresAt)-now)/1000))
 const submit=(action:string)=>run(async()=>{
  await api('bookings/'+b.id+'/'+action,{})
  update()
  location.hash='wallet'
 })
 return <article className="paper spread"><div className="stack">
 <small>#{b.id} · {b.checkedIn?'Checked in':b.status}</small><h2>{b.title}</h2>
 <b>Seat {b.label} · {money(b.price)}</b>
 {b.status==='HELD'&&<><p role="timer">Time remaining {Math.floor(left/60)}:{String(left%60).padStart(2,'0')}</p>
 <small>Simulated payment only. No money will be taken.</small>
 <div className="row"><button disabled={pending||!left} onClick={()=>submit('pay')}>Pay {money(b.price)}</button>
 <button className="outline" disabled={pending} onClick={()=>submit('cancel')}>Release seat</button></div></>}
 {b.status==='CONFIRMED'&&!b.checkedIn&&<button className="outline" disabled={pending} onClick={()=>{if(confirm('Cancel ticket and simulate a full refund?'))submit('cancel')}}>Cancel and refund</button>}
 {error&&<p role="alert">{error}</p>}</div>
 {b.token&&!b.checkedIn&&<div className="qr"><QRCodeSVG value={b.token} size={154} title="Ticket QR code"/><button className="plain" onClick={()=>run(async()=>{await navigator.clipboard.writeText(b.token!);copy(true)})}>{copied?"Copied":"Copy ticket code"}</button></div>}
 </article>
}
export function Wallet({id,rev,update}:Props & {id:number}){
 const tickets=useData<Booking[]>('bookings',rev)?.filter(b=>!id||b.id===id)
 return <section className="stack"><h1>{id?'Checkout':'My tickets'}</h1>
 {tickets?.map(b=><TicketCard key={b.id} b={b} update={update}/>)}
 {tickets?.length===0&&<a href="#">No tickets here yet. Explore events →</a>}</section>
}
