import {test, expect as baseExpect, Page} from '@playwright/test'
import {readFileSync} from 'node:fs'
import {randomUUID} from 'node:crypto'

if(process.env.LOCAL_CHROME)test.use({channel:'chrome'})
test.use({viewport:{width:390,height:844}})
test.setTimeout(90000)
const expect=baseExpect.configure({timeout:20000})
const url=process.env.BASE_URL||'http://127.0.0.1:28080'
const scan=(page:Page)=>page.getByRole('button',{name:'Scan QR code'})
const stop=(page:Page)=>page.getByRole('button',{name:'Stop camera'})

async function post(page:Page,path:string,data:object){
 const response=await page.request.post(url+'/api/'+path,{data,headers:{'X-Requested-With':'SeatLock'}})
 await expect(response).toBeOK()
 return response.json()
}

test.beforeEach(async({page})=>{
 const {organizer}=JSON.parse(readFileSync(process.env.QA_ACCOUNTS||'../../../work/qa-accounts.json','utf8'))
 await post(page,'auth/login',{email:organizer.email,password:organizer.password})
})

test('scanning a paid group QR admits 30 then 20 and rejects reuse',async({page,browser})=>{
 const suffix=randomUUID().slice(0,8)
 const venue=await post(page,'venues',{name:'Camera Hall '+suffix,city:'QA City',rows:8,cols:10})
 const event=await post(page,'events',{title:'Camera Show '+suffix,description:'Scanner test',category:'Culture',
  startsAt:'2035-02-01T18:00:00Z',venueId:venue.id,highDemand:false,price:500,premiumPrice:750})
 const buyer=await browser.newPage()
 await post(buyer,'auth/register',{email:randomUUID()+'@example.org',name:'Scanner tester',password:'Ticket!'+randomUUID()})
 await buyer.goto(url+'/#event/'+event.id)
 await buyer.getByLabel('Number of seats').fill('50')
 await buyer.getByRole('button',{name:'Select seats',exact:true}).click()
 await buyer.getByRole('button',{name:'Reserve 50 seats'}).click()
 await buyer.getByRole('button',{name:'Pay ₹25,000'}).click()
 const qr=buyer.locator('.qr svg')
 await expect(qr).toHaveCount(1)
 const svg=await qr.evaluate(node=>{
  node.setAttribute('width','400')
  node.setAttribute('height','400')
  return new XMLSerializer().serializeToString(node)
 })
 const original=await qr.locator('path').last().getAttribute('d')

 await page.goto(url+'/#manage')
 const tracks=await page.evaluateHandle(async svg=>{
  const image=new Image()
  image.src='data:image/svg+xml;charset=utf-8,'+encodeURIComponent(svg)
  await image.decode()
  const tracks:MediaStreamTrack[]=[]
  navigator.mediaDevices.getUserMedia=async()=>{
   const canvas=document.createElement('canvas')
   canvas.width=640
   canvas.height=480
   const ctx=canvas.getContext('2d')!
   const stream=canvas.captureStream(15)
   const [track]=stream.getVideoTracks()
   tracks.push(track)
   function draw(){
    if(track.readyState==='ended')return
    ctx.fillStyle='white'
    ctx.fillRect(0,0,640,480)
    ctx.drawImage(image,120,40)
    requestAnimationFrame(draw)
   }
   draw()
   return stream
  }
  return tracks
 },svg)
 let submissions=0
 page.on('request',request=>{
  if(request.method()==='POST'&&request.url().endsWith('/api/checkin'))submissions++
 })
 for(const attempt of [1,2,3]){
  await scan(page).click()
  if(attempt<3){
   const arriving=page.getByLabel('Guests arriving')
   await expect(arriving).toHaveValue(attempt===1?'50':'20')
   if(attempt===1)await arriving.fill('30')
   await page.getByRole('button',{name:'Admit guests'}).click()
   await expect(page.getByRole('status')).toContainText(attempt===1?'30 guests admitted · 20 remaining':'20 guests admitted')
   await buyer.reload()
   if(attempt===1){
    await expect(buyer.getByText(/30 of 50 checked in/)).toBeVisible()
    await expect(qr.locator('path').last()).toHaveAttribute('d',original!)
    await expect(buyer.getByText('Cancel and refund')).toHaveCount(0)
   }else{
    await expect(buyer.getByText(/50 seats · Checked in/)).toBeVisible()
    await expect(qr).toHaveCount(0)
   }
  }else await expect(page.getByRole('alert')).toContainText('already checked in')
  await expect.poll(()=>tracks.evaluate(list=>list.map(track=>track.readyState))).toEqual(Array(attempt).fill('ended'))
  await expect(stop(page)).toBeHidden()
  expect(submissions).toBe(Math.min(attempt,2))
 }
 await buyer.close()
})

test('cancel releases a late camera stream and permission denial leaves manual entry usable',async({page})=>{
 await page.goto(url+'/#manage')
 const camera=await page.evaluateHandle(()=>{
  const stream=document.createElement('canvas').captureStream()
  let grant!:()=>void
  navigator.mediaDevices.getUserMedia=()=>new Promise(resolve=>{grant=()=>resolve(stream)})
  return {track:stream.getVideoTracks()[0],resolve:()=>grant(),requested:()=>!!grant}
 })
 await scan(page).click()
 await expect.poll(()=>camera.evaluate(c=>c.requested())).toBe(true)
 await stop(page).click()
 await camera.evaluate(c=>c.resolve())
 await expect.poll(()=>camera.evaluate(c=>c.track.readyState)).toBe('ended')
 await page.evaluate(()=>{
  navigator.mediaDevices.getUserMedia=async()=>{throw new DOMException('Permission denied','NotAllowedError')}
 })
 await scan(page).click()
 await expect(page.getByRole('alert')).toContainText(/permission|camera/i)
 await expect(stop(page)).toBeHidden()
 expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
 await page.getByLabel('Ticket code').fill('invalid-ticket')
 await page.getByRole('button',{name:'Check in',exact:true}).click()
 await expect(page.getByRole('alert')).toContainText('Invalid SeatLock ticket')
 await page.getByLabel('Ticket code').fill('1.'+'A'.repeat(43))
 const response=page.waitForResponse('**/api/checkin/preview')
 await page.getByRole('button',{name:'Check in',exact:true}).click()
 expect((await response).status()).toBe(400)
 await expect(page.getByRole('alert')).toContainText('Invalid ticket')
})
