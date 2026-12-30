import {FormEvent,useState} from 'react'
import {api,useData,useAction,Venue,Show,User,money} from './api'
type Stats={eventId:number;title:string;sold:number;revenue:number;held:number;capacity:number}
export function Manage({events,user,rev,update}:{events:Show[];user:User;rev:number;update:()=>void}){
 const venues=useData<Venue[]>('venues',rev),stats=useData<Stats[]>('analytics',rev)
 const users=useData<User[]>(user.role==='ADMIN'?'users':'',rev)
 const {run,error,pending}=useAction(),[message,set]=useState('')
 function submit(path:string,success:string){
 return (e:FormEvent<HTMLFormElement>)=>{
 e.preventDefault()
 const form=e.currentTarget,data=Object.fromEntries(new FormData(form)) as Record<string,unknown>
 for(const k of ['rows','cols','venueId','price','premiumPrice'])if(k in data)data[k]=Number(data[k])
 if(path==='events'){data.startsAt=new Date(String(data.startsAt)).toISOString();data.highDemand=!!data.highDemand}
 set('')
 run(async()=>{const result=await api<{count:number}>(path,data)
 form.reset();update();set(path==='checkin'&&result.count>1?success+' · '+result.count+' guests admitted':success)})
 }}
 return <section className="stack"><h1>{user.role==='ADMIN'?'Admin':'Organizer'} studio</h1>
 <form className="paper row" onSubmit={submit('checkin','Ticket checked in')}><input required name="token" placeholder="Signed ticket code" aria-label="Ticket code"/><button disabled={pending}>Check in</button></form>
 {(error||message)&&<p role={error?'alert':'status'} className="notice">{error||message}</p>}
 {stats?.map(s=>{
 const event=events.find(e=>e.id===s.eventId)
 return <article className="paper spread" key={s.eventId}><div><h3>{s.title}</h3>
 <p>{s.sold} sold of {s.capacity} · {s.held} held · {money(s.revenue)} revenue</p>
 <progress value={s.sold} max={s.capacity} aria-label="Seats sold"/></div>
 {event&&<button className="outline" disabled={pending} onClick={()=>run(async()=>{await api('events/'+event.id,{active:!event.active},'PATCH');update()})}>{event.active?'Pause sales':'Resume sales'}</button>}</article>
 })}
 <div className="split">
 <form className="stack paper" onSubmit={submit('venues','Venue added')}><h2>Add venue</h2>
 <label>Name<input name="name" required/></label><label>City<input name="city" required/></label>
 <label>Rows<input type="number" min="1" max="26" name="rows" required/></label>
 <label>Seats per row<input type="number" min="1" max="100" name="cols" required/></label>
 <button disabled={pending}>Add venue</button>
 {venues?.map(v=><small key={v.id}>{v.name}, {v.city} · {v.rows} × {v.cols}</small>)}</form>
 <form className="stack paper" onSubmit={submit('events','Event published')}><h2>Create event</h2>
 <label>Title<input required name="title"/></label><label>Description<textarea name="description" required/></label>
 <label>Category<input name="category" required/></label>
 <label>Start (local time)<input type="datetime-local" required name="startsAt"/></label>
 <label>Venue<select aria-label="Venue" required name="venueId">{venues?.map(v=><option value={v.id} key={v.id}>{v.name}, {v.city}</option>)}</select></label>
 <label>Standard ₹<input required type="number" min="1" name="price"/></label>
 <label>Premium ₹ (front quarter)<input required type="number" min="1" name="premiumPrice"/></label>
 <label><input type="checkbox" name="highDemand"/> Enable waiting room</label><button disabled={pending||!venues?.length}>Publish</button></form></div>
 {users&&<div className="paper stack"><h2>Accounts</h2>{users.map(u=><label className="spread" key={u.id}>{u.email}
 <select value={u.role} disabled={pending||u.id===user.id} onChange={e=>run(async()=>{await api('users/'+u.id,{role:e.target.value},'PATCH');update()})}>
 {['CUSTOMER','ORGANIZER','ADMIN'].map(r=><option key={r}>{r}</option>)}</select></label>)}</div>}</section>
}
