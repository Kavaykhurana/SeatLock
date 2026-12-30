import {Component,ReactNode,lazy,Suspense,useEffect,useState} from 'react'
import {createRoot} from 'react-dom/client'
import {ArrowRight,ArrowUpRight,ArrowLeft,Ticket,MapPin,Search,CalendarDays,UserRound,LogOut,ChevronDown,Bell,TicketCheck} from 'lucide-react'
import {api,useAction,useData,User,Show,money,date} from './api'
const BookingPage=lazy(()=>import('./booking').then(m=>({default:m.BookingPage})))
const Wallet=lazy(()=>import('./booking').then(m=>({default:m.Wallet})))
const Manage=lazy(()=>import('./manage').then(m=>({default:m.Manage})))
import '@fontsource-variable/dm-sans'
import './style.css'

const photos:Record<string,string>={Music:'1470229722913-7c0e2dbbafd3',Comedy:'1516280440614-37939bbacd81',Theatre:'1503095396549-807759245b35',Sports:'1574629810360-7efbbe195018',Culture:'1511818966892-d7d671e672a2'}
const covers:Record<string,string>={
 'Blue Hour Quartet':'1511192336575-5a79af67a629','Baseline Finals':'1546519638-68e109498ffc',
 'Letters in Motion':'1547153760-18fc86324498','After the Credits':'1489599849927-2ee91cede3ba',
 'The Reading Room':'1513475382585-d06e58bcb0e0','Wild India on Film':'1473448912268-2022ce9509d8',
 'Prism Festival':'1514525253161-7a46d19cd819','The Pitch Workshop':'1517245386807-bb43f82c33c4',
 'Confetti Club':'1492684223066-81342ee5ff30','Sunroom Sessions':'1506157786151-b8491531f063'
}
function photo(show:Show){
 return '/'+(covers[show.title]??photos[show.category]??'1501386761578-eac5c94b800a')+'.jpg'
}
function Auth({done}:{done:(user:User)=>void}){
 const [newUser,change]=useState(false),{run,pending,error}=useAction()
 const config=useData<{google:boolean}>('auth/config')
 return <form className="paper narrow stack" onSubmit={e=>{e.preventDefault();const values=Object.fromEntries(new FormData(e.currentTarget));run(async()=>done(await api('auth/'+(newUser?'register':'login'),values)))}}>
 <h1>{newUser?'Create account':'Sign in'}</h1>
 {newUser&&<label>Name<input name="name" autoComplete="name" required maxLength={80}/></label>}
 <label>Email<input required name="email" type="email" autoComplete="email"/></label>
 <label>Password<input required name="password" type="password" autoComplete={newUser?'new-password':'current-password'} minLength={newUser?10:1}/></label>
 {newUser&&<small>Use at least 10 characters and at most 72 bytes.</small>}
 {error&&<p role="alert">{error}</p>}
 <button disabled={pending}>{newUser?'Register':'Sign in'}</button>
 {config?.google&&<a className="btn outline" href="/oauth2/authorization/google">Continue with Google</a>}
 <button className="plain" type="button" onClick={()=>change(!newUser)}>{newUser?'Already registered? Sign in':'Create account'}</button></form>
}
function Discover({events}:{events:Show[]}){
 const [index,set]=useState(0),[query,search]=useState(''),[category,filter]=useState(''),[city,locate]=useState('')
 const live=events.filter(e=>e.active&&Date.parse(e.startsAt)>Date.now())
 useEffect(()=>{
 if(!live.some(e=>e.city===city))locate('')
 if(!live.some(e=>e.category===category))filter('')
 },[events,category,city])
 const list=live.filter(e=>(!category||category===e.category)&&(!city||city===e.city)&&[e.title,e.venue,e.city,e.category].join(' ').toLowerCase().includes(query.trim().toLowerCase()))
 const show=live[index%live.length]
 const choices=(field:'category'|'city')=>Array.from(new Set(live.map(e=>e[field])))
 return <>
 {show&&<section className="hero" aria-label="Featured events">
 <img fetchPriority="high" decoding="async" key={show.id} src={photo(show)} alt=""/>
 <div className="heroText" aria-live="polite"><span className="tag">Featured event</span>
 <h1>{show.title}</h1>
 <div className="row meta"><span><CalendarDays/>{date(show.startsAt)}</span><span><MapPin/>{show.venue}, {show.city}</span></div>
 <a className="btn white" href={'#event/'+show.id}>Get tickets <ArrowUpRight/></a></div>
 {live.length>1&&<div className="arrows row"><span>{String(index%live.length+1).padStart(2,'0')} / {String(live.length).padStart(2,'0')}</span>
 <button aria-label="Previous event" onClick={()=>set((index+live.length-1)%live.length)}><ArrowLeft/></button><button aria-label="Next event" onClick={()=>set((index+1)%live.length)}><ArrowRight/></button></div>}
 </section>}
 <section id="events"><div className="spread"><h2>Explore events</h2>
 <div className="row filters"><label className="field"><Search/><input type="search" placeholder="Search events" aria-label="Search events" value={query} onChange={e=>search(e.target.value)}/></label>
 <label className="field"><MapPin/><select aria-label="City" value={city} onChange={e=>locate(e.target.value)}><option value="">All cities</option>{choices('city').map(c=><option key={c}>{c}</option>)}</select><ChevronDown/></label></div></div>
 <div className="row tabs">{['',...choices('category')].map(c=><button key={c} aria-pressed={category===c} onClick={()=>filter(c)}>{c||'All events'}</button>)}</div>
 <div className="grid">{list.map(e=><a className="card" key={e.id} href={'#event/'+e.id}><div className="cover"><img loading="lazy" src={photo(e)} alt=""/><span>{e.category}</span></div><div className="info"><small>{date(e.startsAt)}</small><h3>{e.title}</h3><p>{e.venue}, {e.city}</p><div className="spread"><b>From {money(e.minPrice)}</b><ArrowUpRight/></div></div></a>)}</div>
 {!list.length&&<p className="paper">No upcoming events match your search.</p>}</section></>
}
class Boundary extends Component<{children:ReactNode}>{
 state={error:''}
 static getDerivedStateFromError(e:Error){return {error:e.message}}
 render(){return this.state.error?<div role="alert" className="paper"><p>{this.state.error}</p><button onClick={()=>location.reload()}>Try again</button></div>:this.props.children}
}
function Page({route,user,done}:{route:string;user:User|null;done:(u:User)=>void}){
 const [page,id]=route.split('/'),[rev,bump]=useState(0)
 const update=()=>bump(v=>v+1)
 const events=useData<Show[]>(!page||page==='manage'?'events':'',rev)
 const event=useData<Show>(page==='event'?'events/'+Number(id):'',rev)
 const notes=useData<{id:number;message:string;createdAt:string}[]>(user&&page==='alerts'?'notifications':'',rev)
 useEffect(()=>{
 const stream=new EventSource('/api/stream'+(page==='event'?'?eventId='+Number(id):''))
 let timer=0
 stream.onmessage=()=>{if(!timer)timer=window.setTimeout(()=>{timer=0;update()},650)}
 const poll=setInterval(()=>{if(!document.hidden)update()},20000)
 return ()=>{stream.close();clearTimeout(timer);clearInterval(poll)}
 },[route])
 if(page==='auth'||(!user&&page&&page!=='event'))return <Auth done={done}/>
 if(page==='alerts'&&notes)return <section className="stack"><h1>Notifications</h1>{notes.length?notes.map(n=><article className="paper" key={n.id}>{n.message}<br/><small>{date(n.createdAt)}</small></article>):<p>No notifications yet.</p>}</section>
 if(page==='event'&&event)return <><a className="row back" href="#"><ArrowLeft/> All events</a><div className="split paper"><img className="detail" src={photo(event)} alt=""/><div className="stack"><h1>{event.title}</h1><span><CalendarDays/> {date(event.startsAt)}</span><span><MapPin/> {event.venue}, {event.city}</span><p>{event.description}</p><b>From {money(event.minPrice)}</b></div></div><BookingPage event={event} user={user} rev={rev} update={update}/></>
 if(page==='wallet'||page==='checkout')return <Wallet id={page==='checkout'?Number(id):undefined} rev={rev} update={update}/>
 if(page==='manage'&&events&&user?.role!=='CUSTOMER'&&user)return <Manage events={events} user={user} rev={rev} update={update}/>
 if(!page&&events)return <Discover events={events}/>
 if(!['event','','alerts','manage'].includes(page)||page==='manage'&&user?.role==='CUSTOMER')return <a href="#">Back to discovery</a>
 return <p role="status">Loading…</p>
}
function App(){
 const [user,set]=useState<User|null>(),[route,nav]=useState(location.hash.slice(1)),{run,error}=useAction()
 useEffect(()=>{
 api<User>('auth/me').then(set).catch(()=>set(null))
 const sync=()=>{nav(location.hash.slice(1));window.scrollTo(0,0)}
 const logout=()=>set(null)
 window.addEventListener('hashchange',sync);window.addEventListener('signedout',logout)
 return ()=>{window.removeEventListener('hashchange',sync);window.removeEventListener('signedout',logout)}
 },[])
 return <><header><a href="#" className="brand"><Ticket/>SeatLock</a>
 <nav><a href="#" aria-current={!route||route.startsWith('event/')?'page':undefined}>Discover</a>
 <a href="#wallet" aria-current={/^wallet|^checkout/.test(route)?'page':undefined}><TicketCheck/> My tickets</a>
 {user&&user.role!=='CUSTOMER'&&<a href="#manage" aria-current={route==='manage'?'page':undefined}>{user.role==='ADMIN'?'Admin':'Organizer'}</a>}</nav>
 {user?<div className="row"><a href="#alerts" aria-label="Notifications"><Bell/></a><button className="outline" onClick={()=>run(async()=>{await api('auth/logout',{});set(null);location.hash=''})} title={user.email}><LogOut/> Sign out</button></div>:<a className="btn" href={'#auth/'+route.replace(/^auth\//,'')}><UserRound/> Sign in</a>}</header>
 <aside>Demo calendar · Sample bookings · Simulated payments</aside>
 {error&&<p role="alert">{error}</p>}
 {location.search.includes('login=failed')&&!user&&<p role="alert">Google sign-in failed. Try again.</p>}
 <main key={route+user?.id}><Boundary><Suspense fallback={<p role="status">Loading…</p>}>{user===undefined&&route&&!route.startsWith('event/')?<p role="status">Loading…</p>:<Page route={route} user={user??null} done={u=>{set(u);if(route.startsWith('auth'))location.hash=route.slice(5)}}/>}</Suspense></Boundary></main></>
}
createRoot(document.getElementById('root')!).render(<App/>)
