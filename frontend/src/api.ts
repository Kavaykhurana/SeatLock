import {useState,useEffect} from 'react'
export type User={id:number;role:string;name:string;email:string}
export type Venue={id:number;name:string;city:string;rows:number;cols:number}
export type Show=Venue & {title:string;description:string;category:string;startsAt:string;venue:string;highDemand:boolean;active:boolean;minPrice:number;ownerId:number}
export type Seat={id:number;label:string;category:string;price:number;status:string}
export type Booking=Seat & {eventId:number;title:string;expiresAt:string;checkedIn:boolean;groupId:number|null;token?:string|null}
export const money=(amount:number)=>'₹'+amount.toLocaleString('en-IN')
export const date=(time:string)=>new Date(time).toLocaleString('en-IN',{weekday:'short',day:'numeric',month:'short',year:'numeric',hour:'numeric',minute:'2-digit',timeZone:'Asia/Kolkata'})+' IST'
let refreshing:Promise<Response>|undefined
export async function api<T=unknown>(path:string,body?:object,method=body?'POST':'GET'):Promise<T>{
 const send=async()=>{
  const request=()=>fetch('/api/'+path,{method,body:JSON.stringify(body),headers:{'Content-Type':'application/json','X-Requested-With':'SeatLock'}})
  let response=await request()
  // Only idempotent payment/cancellation calls can be retried automatically.
  for(let attempt=0;response.status===429&&attempt<3&&/^bookings\/(?:\d+|group)\/(pay|cancel)$/.test(path);attempt++){
   const delay=Math.min(5,Math.max(1,Number(response.headers.get('Retry-After'))||1))
   await new Promise(resolve=>setTimeout(resolve,delay*1000))
   response=await request()
  }
  return response
 }
 let res=await send()
 if(res.status===401 && (!path.startsWith('auth/')||path==='auth/me')){
 const session=await (refreshing??=fetch('/api/auth/refresh',{method:'POST',headers:{'X-Requested-With':'SeatLock'}}).finally(()=>refreshing=undefined))
 if(session.ok)res=await send()
 else if(path!=='auth/me')window.dispatchEvent(new Event('signedout'))
 }
 const value=await res.json().catch(()=>undefined)
 if(!res.ok)throw Error(value?.message || (res.status===429?'Too many requests. Try again shortly.':'Request failed ('+res.status+')'))
 return value
}
export function useData<T>(path:string,rev=0){
 const [data,set]=useState<T>(),[error,fail]=useState('')
 useEffect(()=>{if(!path)return;let alive=true
 api<T>(path).then(v=>{if(alive){set(v);fail('')}}).catch(e=>{if(alive)fail(e.message)})
 return ()=>{alive=false}
 },[path,rev])
 if(error)throw Error(error)
 return data
}
export function useAction(){
 const [pending,set]=useState(false),[error,fail]=useState('')
 async function run(fn:()=>Promise<unknown>){if(pending)return;set(true);fail('')
 try{await fn()}catch(e){fail(String((e as Error).message))}finally{set(false)}}
 return {run,pending,error}
}
