import {test,expect} from '@playwright/test'
import {randomUUID} from 'node:crypto'
if(process.env.LOCAL_CHROME)test.use({channel:"chrome"})
const url=process.env.BASE_URL||'http://127.0.0.1:28080'
test('discover, register, reserve, pay and refund', async({page})=>{
 await page.goto(url)
 await expect(page.getByRole('heading',{name:'Midnight Frequencies'}).first()).toBeVisible()
 await page.evaluate(()=>document.fonts.ready)
 if(process.env.CAPTURE)await page.screenshot({path:'../docs/screenshots/home.png',fullPage:true})
 await page.getByLabel('Search events').fill('standup')
 await expect(page.locator('.card')).toHaveCount(1)
 await page.locator('.card').click()
 const choice=page.getByRole('button',{name:/^A\d+ AVAILABLE/}).first()
 await choice.click()
 const label=await choice.getAttribute('aria-label')
 await page.getByText('Sign in to reserve').click()
 await page.getByText('Create account').click()
 await page.getByLabel('Name',{exact:true}).fill('Ticket tester')
 await page.getByLabel('Email',{exact:true}).fill(randomUUID()+'@example.org')
 await page.getByLabel('Password',{exact:true}).fill(randomUUID())
 await page.getByRole('button',{name:'Register',exact:true}).click()
 await expect(page.getByRole('button',{name:label!,exact:true})).toHaveAttribute('aria-pressed','true')
 if(process.env.CAPTURE)await page.screenshot({path:'../docs/screenshots/seats.png',fullPage:true})
 await page.getByText('Reserve seat').click()
 await expect(page.getByRole('timer')).toBeVisible()
 let attempts=0
 await page.route('**/api/bookings/*/pay',route=>{
  attempts++
  return attempts===1?route.fulfill({status:429,headers:{'Retry-After':'1'},contentType:'application/json',body:'{"message":"Please retry shortly."}'}):route.continue()
 })
 await page.getByRole('button',{name:/^Pay /}).click()
 await expect.poll(()=>attempts).toBeGreaterThanOrEqual(2)
 await expect(page.locator('.qr svg')).toBeVisible()
 page.on('dialog',d=>d.accept())
 await page.getByText('Cancel and refund').click()
 await expect(page.getByText(/REFUNDED/)).toBeVisible()
})
test('mobile discovery and map fit viewport',async({page})=>{
 await page.setViewportSize({width:375,height:780})
 await page.goto(url)
 await expect.poll(()=>page.locator('.card').count()).toBeGreaterThanOrEqual(15)
 expect(await page.locator('.tabs').evaluate(el=>el.scrollWidth<=el.clientWidth)).toBe(true)
 await page.getByText('Get tickets').click()
 await expect(page.locator('.seats button').first()).toBeVisible()
 expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBeLessThanOrEqual(375)
})

test('public discovery renders while session lookup is pending',async({page})=>{
 let release!:()=>void
 const pending=new Promise<void>(resolve=>{release=resolve})
 await page.route('**/api/auth/me',async route=>{
  await pending
  await route.fulfill({status:401,contentType:'application/json',body:'{"message":"Sign in required"}'})
 })
 try {
  await page.goto(url)
  await expect(page.locator('.hero h1')).toBeVisible()
  await expect.poll(()=>page.locator('.card').count()).toBeGreaterThanOrEqual(15)
 } finally {release()}
})

test('live seat availability follows another customer hold and release',async({browser})=>{
 const contexts=await Promise.all([browser.newContext(),browser.newContext()])
 try {
  for(const ctx of contexts){
   const response=await ctx.request.post(url+'/api/auth/register',{
    headers:{'X-Requested-With':'SeatLock'},
    data:{name:'Live seat tester',email:randomUUID()+'@example.org',password:randomUUID()}
   })
   expect(response.status()).toBe(200)
  }
  const pages=await Promise.all(contexts.map(ctx=>ctx.newPage()))
  await Promise.all(pages.map(page=>page.goto(url+'/#event/2')))
  const chosen=pages[0].getByRole('button',{name:/^A\d+ AVAILABLE/}).first()
  await expect(chosen).toBeVisible()
  await expect(pages[1].locator('.seats')).toBeVisible()
  const label=(await chosen.getAttribute('aria-label'))!.split(' ')[0]
  await chosen.click()
  await pages[0].getByRole('button',{name:'Reserve seat',exact:true}).click()
  await expect(pages[0].getByRole('timer')).toBeVisible()
  await expect(pages[1].getByRole('button',{name:label+' HELD',exact:true})).toBeDisabled({timeout:15000})
  await pages[0].getByRole('button',{name:'Release seat'}).click()
  await expect(pages[1].getByRole('button',{name:label+' AVAILABLE',exact:true})).toBeEnabled({timeout:15000})
 } finally {await Promise.all(contexts.map(ctx=>ctx.close()))}
})
