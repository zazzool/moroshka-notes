import test from 'node:test'
import assert from 'node:assert/strict'
import {mkdtempSync,rmSync,readFileSync,statSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {randomUUID} from 'node:crypto'
import {application} from '../server/app.mjs'

const validXml='<?xml version="1.0"?><d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:response><d:propstat><d:prop><d:resourcetype><d:collection/><c:calendar/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>'
async function fixture(t){
  const dir=mkdtempSync(join(tmpdir(),'moroshka-caldav-')),token=randomUUID(),actionsToken=randomUUID()
  const files=new Map(),calls=[];let mode='normal'
  const request=async(url,options)=>{
    calls.push({url,method:options.method,headers:options.headers,redirect:options.redirect,body:options.body})
    if(mode==='denied')return new Response('',{status:401})
    if(options.method==='PROPFIND')return new Response(mode==='not-calendar'?'<root/>':validXml,{status:207})
    if(options.method==='PUT'){
      assert.equal(options.headers['If-None-Match'],'*')
      if(files.has(url))return new Response('',{status:412})
      files.set(url,options.body)
      if(mode==='timeout-after-write')throw Error('simulated timeout')
      return new Response(null,{status:201})
    }
    if(options.method==='GET')return files.has(url)?new Response(files.get(url),{status:200}):new Response('',{status:404})
    throw Error('unexpected request')
  }
  const server=application({dir,token,actionsToken},request)
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve))
  t.after(async()=>{await new Promise(resolve=>server.close(resolve));rmSync(dir,{recursive:true,force:true})})
  const origin='http://127.0.0.1:'+server.address().port
  const api=(path,method='GET',body,key=token,headers={})=>fetch(origin+path,{method,headers:{Authorization:'Bearer '+key,'Content-Type':'application/json',...headers},body:body===undefined?undefined:JSON.stringify(body)})
  const configure=(revision='none')=>api('/api/calendar/config','PUT',{revision,action:'replace',collection:'https://calendar.example.test/dav/user/personal/',username:'owner',password:'synthetic-app-password'})
  return {dir,api,configure,actionsToken,files,calls,setMode:value=>{mode=value}}
}
test('CalDAV settings are owner-only, verified, revision checked and redacted',async t=>{
  const f=await fixture(t)
  assert.deepEqual(await (await f.api('/api/calendar/config')).json(),{revision:'none',configured:false,collection:null,username:null})
  assert.equal((await f.api('/api/calendar/config','PUT',{revision:'none',action:'replace',collection:'http://evil.test/',username:'owner',password:'password'})).status,400)
  for(const collection of ['https://metadata.google.internal/','https://metadata.google.internal./','https://user:pass@example.test/dav/','https://example.test/dav?secret=x','https://example.test/dav']){
    assert.equal((await f.api('/api/calendar/config','PUT',{revision:'none',action:'replace',collection,username:'owner',password:'password'})).status,400)
  }
  assert.equal((await f.api('/api/calendar/config','PUT',{revision:'none',action:'replace',collection:'https://evil.test/',username:'owner',password:'password'},f.actionsToken)).status,401)
  assert.equal((await f.api('/api/calendar/config','PUT',{revision:'none',action:'remove'},undefined,{Origin:'https://evil.test'})).status,403)
  f.setMode('not-calendar');assert.equal((await f.configure()).status,400)
  f.setMode('normal');const saved=await f.configure();assert.equal(saved.status,200)
  const status=await saved.json();assert.equal(status.configured,true);assert.equal(JSON.stringify(status).includes('synthetic-app-password'),false)
  assert.equal(statSync(join(f.dir,'.caldav-settings-v1.json')).mode&0o077,0)
  assert.ok(readFileSync(join(f.dir,'.caldav-settings-v1.json'),'utf8').includes('synthetic-app-password'))
  assert.equal((await f.configure()).status,409)
  assert.equal((await f.api('/api/calendar/config/test','POST',{})).status,200)
  assert.ok(f.calls.every(call=>call.redirect==='error'))
  assert.equal((await f.api('/api/calendar/config','PUT',{revision:status.revision,action:'remove'})).status,200)
  assert.equal((await f.api('/api/calendar/config/test','POST',{})).status,409)
})
test('CalDAV saves once, verifies readback and retries an uncertain response safely',async t=>{
  const f=await fixture(t);const configured=await f.configure();assert.equal(configured.status,200)
  const configRevision=(await configured.json()).revision
  const noteId=randomUUID(), metadata='<!-- moroshka-keep-json-base64: c2VjcmV0 -->'
  const event={noteId,configRevision,title:'Встреча',text:metadata+'\n\n# Встреча\n\nКонтекст',start:1772971200000,end:1772976600000}
  assert.equal((await f.api('/api/calendar/events','POST',event,f.actionsToken)).status,401)
  assert.equal((await f.api('/api/calendar/events','POST',event,undefined,{Origin:'https://evil.test'})).status,403)
  assert.equal((await f.api('/api/calendar/events','POST',{...event,configRevision:'old'})).status,409)
  f.setMode('denied');assert.equal((await f.api('/api/calendar/events','POST',event)).status,400);f.setMode('normal')
  const first=await f.api('/api/calendar/events','POST',event);assert.equal(first.status,200)
  const result=await first.json();assert.equal(result.confirmed,true);assert.equal(result.existing,false)
  assert.equal(f.files.size,1)
  const [uri,ics]=[...f.files.entries()][0]
  assert.ok(ics.includes('SUMMARY:Встреча')&&ics.includes('Контекст')&&!ics.includes(metadata))
  assert.ok(ics.includes('DTSTART:20260308T120000Z')&&ics.includes('DTEND:20260308T133000Z'))
  // User edits on the calendar are never overwritten by a retry.
  const edited=ics.replace('SUMMARY:Встреча','SUMMARY:Изменено вручную');f.files.set(uri,edited)
  const second=await f.api('/api/calendar/events','POST',event);assert.equal(second.status,200)
  assert.equal((await second.json()).existing,true);assert.equal(f.files.get(uri),edited)
  f.setMode('timeout-after-write')
  const uncertain=await f.api('/api/calendar/events','POST',{...event,noteId:randomUUID()})
  assert.equal(uncertain.status,200);assert.equal((await uncertain.json()).confirmed,true)
  assert.equal(f.files.size,2)
  f.setMode('normal')
  const copy=await f.api('/api/calendar/events','POST',{...event,copyNonce:randomUUID()})
  assert.equal(copy.status,200);assert.equal((await copy.json()).existing,false);assert.equal(f.files.size,3)
  // A conflicting resource is never accepted as our event.
  f.setMode('normal');f.files.set(uri,edited.replace(/UID:[^\r]+/,'UID:someone-else'))
  assert.equal((await f.api('/api/calendar/events','POST',event)).status,409)
  assert.equal(f.files.get(uri).includes('UID:someone-else'),true)
})
