import test from 'node:test'
import assert from 'node:assert/strict'
import {mkdtempSync,rmSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {createHash,randomUUID} from 'node:crypto'
import {application} from '../server/app.mjs'
import {attachmentDeclaration,attachmentRefs} from '../web/attachment-format.mjs'
import {encodeArchive,decodeArchiveBundle} from '../web/backup.mjs'
import {feedContent} from '../web/media-format.mjs'

const bytes=Buffer.from('synthetic attachment content'), id=createHash('sha256').update(bytes).digest('hex')
const text='# Заметка\n\n'+attachmentDeclaration(id,'тест.pdf')
test('attachment archives preserve verified bytes and reject missing or corrupted files',async()=>{
  assert.deepEqual(attachmentRefs('```\n'+text+'\n```'),[])
  assert.equal(feedContent(text).body,'📎 тест.pdf')
  const note={id:randomUUID(),text}
  await assert.rejects(encodeArchive([note]),/отсутствует вложение/)
  const raw=await encodeArchive([note],null,async()=>bytes)
  const bundle=await decodeArchiveBundle(raw)
  assert.deepEqual(Buffer.from(bundle.attachments.get(id)),bytes)
  const modified=JSON.parse(new TextDecoder().decode(raw));modified.attachments[0].data=Buffer.from('bad').toString('base64')
  await assert.rejects(decodeArchiveBundle(new TextEncoder().encode(JSON.stringify(modified))),/Контрольная сумма/)
  modified.version=2;delete modified.attachments
  await assert.rejects(decodeArchiveBundle(new TextEncoder().encode(JSON.stringify(modified))),/отсутствует вложение/)
})
test('assets require ownership, verified content, and capable clients before changing a note',async t=>{
  const dir=mkdtempSync(join(tmpdir(),'moroshka-assets-')),token=randomUUID(),actionsToken=randomUUID()
  const server=application({dir,token,actionsToken})
  await new Promise(r=>server.listen(0,'127.0.0.1',r))
  t.after(async()=>{await new Promise(r=>server.close(r));rmSync(dir,{recursive:true,force:true})})
  const api=(path,method='GET',data,cap=true,key=token)=>fetch('http://127.0.0.1:'+server.address().port+path,{method,headers:{Authorization:'Bearer '+key,'Content-Type':'application/json',...(cap?{'X-Moroshka-Capabilities':'assets-v1'}:{})},body:data===undefined?undefined:JSON.stringify(data)})
  const note='/api/notes/'+randomUUID(),asset='/api/assets/'+id
  assert.equal((await api(note,'PUT',{text,base:null})).status,409)
  assert.equal((await api(asset,'PUT',{data:bytes.toString('base64')},true,actionsToken)).status,401)
  assert.equal((await api('/api/assets/'+'0'.repeat(64),'PUT',{data:bytes.toString('base64')})).status,400)
  assert.equal((await api(asset,'PUT',{data:bytes.toString('base64')})).status,200)
  assert.deepEqual(await (await api(asset)).json(),{id,data:bytes.toString('base64')})
  const saved=await api(note,'PUT',{text,base:null});assert.equal(saved.status,200)
  const {revision}=await saved.json()
  assert.equal((await api(note,'PUT',{text:'# Старый клиент',base:revision},false)).status,409)
  assert.equal((await api(note,'DELETE',{base:revision},false)).status,409)
  assert.equal((await api(note,'DELETE',{base:revision})).status,200)
})
