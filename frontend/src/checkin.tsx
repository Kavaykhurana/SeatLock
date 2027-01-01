import {useEffect,useRef,useState} from 'react'
import {CircleAlert,CircleCheck,ScanQrCode,X} from 'lucide-react'
import {api} from './api'

type Pass={total:number,remaining:number}
type Result={error:boolean,text:string}
export function CheckIn(){
 const [scanning,scan]=useState(false)
 const [pending,busy]=useState(false)
 const [result,show]=useState<Result>()
 const [group,setGroup]=useState<Pass & {token:string}>()
 const manual=useRef<HTMLInputElement>(null)

 async function admit(token:string, arriving?:number){
  scan(false)
  if(!/^[1-9]\d{0,18}\.[A-Za-z0-9_-]{43}$/.test(token)){
   show({error:true,text:'Invalid SeatLock ticket. Scan a pass or enter its signed code.'})
   return
  }
  busy(true)
  show(undefined)
  try{
   const pass=group??await api<Pass>('checkin/preview',{token})
   if(pass.total>1 && arriving===undefined){
    setGroup({...pass,token})
    return
   }
   setGroup(undefined)
   const {count,remaining}=await api<Pass & {count:number}>('checkin',{
    token,count:arriving??1,expectedRemaining:pass.remaining
   })
   if(manual.current)manual.current.value=''
   show({error:false,text:remaining
    ?count+(count===1?' guest':' guests')+' admitted · '+remaining+' remaining'
    :count>1?'Ticket checked in · '+count+' guests admitted':'Ticket checked in'})
  }catch(e){
   show({error:true,text:(e as Error).message})
  }finally{busy(false)}
 }
 return <section className="paper gate" aria-label="Ticket check-in">
  <div className="spread"><h2>Ticket check-in</h2>
   {scanning?<button className="outline" onClick={()=>scan(false)}><X/>Stop camera</button>:
    !group&&<button disabled={pending} onClick={()=>{show(undefined);scan(true)}}><ScanQrCode/>Scan QR code</button>}
  </div>
  {scanning?<Camera admit={admit} cancel={text=>{scan(false);if(text)show({error:true,text})}}/>:group?
   <form className="stack" onSubmit={e=>{
    e.preventDefault()
    if(!pending)admit(group.token,Number(new FormData(e.currentTarget).get('count')))
   }}>
    <p role="status">{group.remaining} of {group.total} guests remaining</p>
    <label className="row">Guests arriving
     <input autoFocus required type="number" name="count" aria-label="Guests arriving" min={1} max={group.remaining} defaultValue={group.remaining}/>
    </label>
    <div className="row">
     <button disabled={pending}>Admit guests</button>
     <button type="button" className="outline" onClick={()=>setGroup(undefined)}>Cancel</button>
    </div>
   </form>:<>
   {pending?<p role="status">Checking ticket…</p>:result?
     <p className="gate-result" role={result.error?'alert':'status'}>
      {result.error?<CircleAlert/>:<CircleCheck/>}{result.text}
     </p>:<small>Single tickets check in automatically. For groups, choose how many guests are here.</small>}
   <form className="row" onSubmit={e=>{e.preventDefault();if(!pending)admit(manual.current!.value.trim())}}>
    <input ref={manual} required name="token" placeholder="Signed ticket code" aria-label="Ticket code" autoComplete="off"/>
    <button className="outline" disabled={pending}>Check in</button>
   </form>
  </>}
 </section>
}

function Camera({admit,cancel}:{admit:(token:string)=>void;cancel:(text?:string)=>void}){
 const video=useRef<HTMLVideoElement>(null)
 const [ready,setReady]=useState(false)
 useEffect(()=>{
  const preview=video.current!
  let stream:MediaStream|undefined, timer=0, stopped=false
  function stop(){
   stopped=true
   clearTimeout(timer)
   stream?.getTracks().forEach(track=>track.stop())
   preview.srcObject=null
  }
  function close(text?:string){
   if(stopped)return
   stop()
   cancel(text)
  }
  function hide(){if(document.hidden)close()}
  function leave(){close()}
  async function open(){
   if(!navigator.mediaDevices?.getUserMedia){
    close('Camera unavailable. Open SeatLock over HTTPS or enter the signed ticket code.')
    return
   }
   try{
    stream=await navigator.mediaDevices.getUserMedia({audio:false,video:{facingMode:{ideal:'environment'}}})
    // Permission may be granted after the organizer has left the scanner.
    if(stopped){stop();return}
    stream.getVideoTracks()[0].onended=()=>close('Camera disconnected. Try again or enter the ticket code.')
    preview.srcObject=stream
    const [{default:read}]=await Promise.all([import('jsqr'),preview.play()])
    if(stopped)return
    setReady(true)
    const canvas=document.createElement('canvas')
    const ctx=canvas.getContext('2d',{willReadFrequently:true})!
    function frame(){
     if(stopped)return
     try{
      const w=preview.videoWidth,h=preview.videoHeight,side=Math.min(w,h)
      if(side && preview.readyState>=2){
       // Decode only the square visible in the preview, at most six times per second.
       const n=Math.min(640,side)
       if(canvas.width!==n)canvas.width=canvas.height=n
       ctx.drawImage(preview,(w-side)/2,(h-side)/2,side,side,0,0,n,n)
       const code=read(ctx.getImageData(0,0,n,n).data,n,n,{inversionAttempts:'dontInvert'})
       if(code){
        stop()
        admit(code.data)
        return
       }
      }
      timer=window.setTimeout(frame,170)
     }catch{close('Could not read the camera. Try again or enter the ticket code.')}
    }
    frame()
   }catch(e){
    close(e instanceof DOMException && e.name==='NotAllowedError'
     ?'Camera permission denied. Allow camera access in your browser or enter the ticket code.'
     :'Camera unavailable. Close other camera apps or enter the ticket code.')
   }
  }
  document.addEventListener('visibilitychange',hide)
  window.addEventListener('pagehide',leave)
  open()
  return ()=>{
   stop()
   document.removeEventListener('visibilitychange',hide)
   window.removeEventListener('pagehide',leave)
  }
 },[])
 return <>
  <small aria-live="polite">{ready?'Center one QR code. For groups, confirm the number arriving next.':'Allow camera access to scan a ticket.'}</small>
  <div className="viewfinder"><video muted playsInline autoPlay ref={video} aria-label="Live QR scanner"/></div>
 </>
}
