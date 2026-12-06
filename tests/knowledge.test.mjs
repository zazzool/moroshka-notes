import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync,rmSync,readFileSync,writeFileSync,existsSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { randomUUID } from 'node:crypto'
import { request as httpRequest } from 'node:http'
import { application } from '../server/app.mjs'
import { digest } from '../server/vault.mjs'
import { applyProposal,appendLink } from '../web/knowledge.mjs'
import { titleOf, tagsOf, linksOf, scan, renameHeading } from '../web/markdown.mjs'

async function fixture(t){
  const dir=mkdtempSync(join(tmpdir(),'moroshka-knowledge-'))
  const token=randomUUID(),actionsToken=randomUUID(),mcpToken=randomUUID(),calls=[]
  let override=null
  const server=application({dir,token,actionsToken,mcpToken,model:'test/chat',embeddingModel:'test/vector',
    openrouterKey:'fixture',publicUrl:'https://notes.example.org'},async (url,req)=>{
    const body=JSON.parse(req.body);calls.push({url,body})
    if(override)return override(url,body)
    if(url.endsWith('/embeddings'))return Response.json({data:body.input.map((s,index)=>({
      index,embedding:/сон|спать|бессонниц/i.test(s)?[1,0]:[0,1]}))})
    return Response.json({choices:[{message:{content:JSON.stringify({title:'Предложение',category:'idea',tags:['сон','Сон','исследование']})}}]})
  })
  await new Promise(r=>server.listen(0,'127.0.0.1',r))
  t.after(async()=>{await new Promise(r=>server.close(r));rmSync(dir,{recursive:true,force:true})})
  const origin='http://127.0.0.1:'+server.address().port
  const api=(path,method='GET',body,key=token,headers={})=>{
    const data=body===undefined?undefined:JSON.stringify(body)
    if(path!=='/mcp')return fetch(origin+path,{method,headers:{Authorization:'Bearer '+key,'Content-Type':'application/json',...headers},body:data})
    // Native HTTP request preserves the exact authority under test; fetch may
    // normalize Host to the local fixture URL.
    return new Promise((resolve,reject)=>{
      const req=httpRequest(origin+path,{method,headers:{Authorization:'Bearer '+key,
        'Content-Type':'application/json',Host:'notes.example.org',...headers,
        ...(data===undefined?{}:{'Content-Length':Buffer.byteLength(data)})}},res=>{
        const chunks=[]
        res.on('data',chunk=>chunks.push(chunk))
        res.on('error',reject)
        res.on('end',()=>resolve(new Response(res.statusCode===202||res.statusCode===204?null:Buffer.concat(chunks),
          {status:res.statusCode,headers:res.headers})))
      })
      req.on('error',reject)
      req.end(data)
    })
  }
  async function add(text,id=randomUUID(),base=null){
    const res=await api('/api/notes/'+id,'PUT',{text,base});assert.equal(res.status,200);return res.json()
  }
  return {dir,token,actionsToken,mcpToken,calls,api,add,setOverride:f=>{override=f}}
}

test('AI proposals are explicit, validated, revision pinned and never mutate Markdown',async t=>{
  const {api,add,calls,setOverride,actionsToken}=await fixture(t)
  const n=await add('# Original\n\nСон\n\n- [ ] задача')
  const input={id:n.id,revision:n.revision}
  assert.equal((await api('/api/ai/analyze','POST',input)).status,400)
  assert.equal((await api('/api/ai/analyze','POST',{...input,consent:true},actionsToken)).status,401)
  assert.equal(calls.length,0)
  const result=await (await api('/api/ai/analyze','POST',{...input,consent:true})).json()
  assert.deepEqual(result,{...input,title:'Предложение',category:'idea',tags:['сон','исследование'],truncated:false})
  assert.equal(calls[0].body.messages[1].content,n.text)
  assert.deepEqual(calls[0].body.provider,{require_parameters:true,data_collection:'deny',zdr:true})
  assert.equal((await (await api('/api/notes')).json()).notes[0].text,n.text)
  setOverride(()=>Response.json({choices:[{message:{content:'{"title":"bad","category":"bad","tags":[]}'}}]}))
  assert.equal((await api('/api/ai/analyze','POST',{...input,consent:true})).status,502)
  await add('# New',n.id,n.revision)
  const before=calls.length
  assert.equal((await api('/api/ai/analyze','POST',{...input,consent:true})).status,409)
  assert.equal(calls.length,before)
})

test('task and event suggestions require consent, cite source and preserve the note',async t=>{
  const {api,add,calls,setOverride}=await fixture(t)
  const n=await add('# План\n\nПозвонить врачу. Встреча в пятницу.')
  const input={id:n.id,revision:n.revision}
  assert.equal((await api('/api/ai/plans','POST',input)).status,400)
  assert.equal(calls.length,0)
  setOverride(()=>Response.json({choices:[{message:{content:JSON.stringify({items:[
    {kind:'task',title:'Позвонить врачу',quote:'Позвонить врачу'},
    {kind:'event',title:'Встреча',quote:'Встреча в пятницу'}]})}}]}))
  const result=await (await api('/api/ai/plans','POST',{...input,consent:true})).json()
  assert.equal(result.items.length,2)
  assert.equal((await (await api('/api/notes')).json()).notes[0].text,n.text)
  setOverride(()=>Response.json({choices:[{message:{content:JSON.stringify({items:[{kind:'event',title:'Выдумка',quote:'не было'}]})}}]}))
  assert.equal((await api('/api/ai/plans','POST',{...input,consent:true})).status,502)
  await add('# Изменено',n.id,n.revision)
  assert.equal((await api('/api/ai/plans','POST',{...input,consent:true})).status,409)
})

test('AI excludes imported metadata, keeps code examples and grounds suggestions in the original',async t=>{
  const {api,add,calls,setOverride}=await fixture(t)
  const hidden='<!-- moroshka-keep-json-base64: '+Buffer.from('synthetic private export').toString('base64')+' -->'
  const photo='<!-- moroshka-photo: '+ 'a'.repeat(64) +' -->'
  const text=hidden+'\n'+photo+'\n\n# План\n\nПозвонить врачу\n\n```\n'+hidden+'\n```'
  const n=await add(text), input={id:n.id,revision:n.revision,consent:true}
  const result=await (await api('/api/ai/analyze','POST',input)).json()
  assert.equal(result.truncated,false)
  const sent=calls.at(-1).body.messages[1].content
  assert.ok(!sent.includes(photo))
  assert.ok(sent.trimStart().startsWith('# План'))
  assert.ok(sent.includes('```\n'+hidden+'\n```'))
  assert.equal(sent.split(hidden).length,2)
  setOverride(()=>Response.json({choices:[{message:{content:JSON.stringify({items:[{kind:'task',title:'Позвонить',quote:'Позвонить врачу'}]})}}]}))
  assert.equal((await api('/api/ai/plans','POST',input)).status,200)
  assert.equal(calls.at(-1).body.messages[1].content,sent)
  setOverride(null)
  await api('/api/ai/index','POST',{notes:[{id:n.id,revision:n.revision}],consent:true})
  assert.equal(calls.at(-1).body.input[0],sent)
  assert.equal((await (await api('/api/notes')).json()).notes[0].text,text)
  const split=await add('# Раздел\n'+hidden+'\nДействие')
  setOverride(()=>Response.json({choices:[{message:{content:JSON.stringify({items:[{kind:'task',title:'Действие',quote:'# Раздел\nДействие'}]})}}]}))
  assert.equal((await api('/api/ai/plans','POST',{id:split.id,revision:split.revision,consent:true})).status,502)
})

test('semantic index requires consent, reuses exact revisions and hides stale/deleted vectors',async t=>{
  const {api,add,calls,dir}=await fixture(t)
  const a=await add('# Сон\nБессонница'),b=await add('# Спать\nсон'),c=await add('# Сад\nРастения')
  const requested=[a,b,c].map(({id,revision})=>({id,revision}))
  assert.equal((await api('/api/ai/index','POST',{notes:requested})).status,400)
  assert.equal(calls.length,0)
  const status=await (await api('/api/ai/index','POST',{notes:requested,consent:true})).json()
  assert.equal(status.indexed,3)
  assert.equal(calls.length,1)
  assert.deepEqual(calls[0].body.provider,{data_collection:'deny',zdr:true})
  assert.equal((await api('/api/ai/index','POST',{notes:requested,consent:true})).status,200)
  assert.equal(calls.length,1)
  const result=await (await api('/api/ai/search','POST',{query:'сон',consent:true})).json()
  assert.deepEqual(new Set(result.notes.map(n=>n.id)),new Set([a.id,b.id]))
  assert.equal(calls.length,2)
  const related=await (await api('/api/ai/related','POST',{id:a.id,revision:a.revision})).json()
  assert.deepEqual(related.notes.map(n=>n.id),[b.id])
  assert.equal(calls.length,2)
  await add('# Садовая работа',b.id,b.revision)
  assert.equal((await api('/api/notes/'+c.id,'DELETE',{base:c.revision})).status,200)
  assert.equal(existsSync(join(dir,'semantic-v1',b.id+'.json')),false)
  assert.equal(existsSync(join(dir,'semantic-v1',c.id+'.json')),false)
  assert.equal((await (await api('/api/ai/status')).json()).indexed,1)
  assert.deepEqual((await (await api('/api/ai/related','POST',{id:a.id,revision:a.revision})).json()).notes,[])
  assert.equal((await api('/api/ai/index','POST',{notes:[requested[1]],consent:true})).status,409)
  assert.equal((await (await api('/api/ai/index','DELETE')).json()).indexed,0)
  assert.equal((await api('/api/ai/search','POST',{query:'сон',consent:true})).status,409)
  assert.equal((await (await api('/api/notes')).json()).notes.length,2)
})

test('MCP modern and legacy read-only tools have an independent bearer scope',async t=>{
  const {api,add,token,actionsToken,mcpToken}=await fixture(t)
  const note=await add('# Сон\nТекст')
  const send=(method,params={},headers={},key=mcpToken,id=1)=>api('/mcp','POST',{jsonrpc:'2.0',id,method,params},key,headers)
  for(const key of [token,actionsToken,'wrong'])assert.equal((await send('tools/list',{}, {},key)).status,401)
  assert.equal((await api('/api/notes','GET',undefined,mcpToken)).status,401)
  assert.equal((await send('tools/list',{}, {Origin:'https://evil.invalid'})).status,403)
  assert.equal((await send('tools/list',{}, {Host:'evil.invalid'})).status,403)
  assert.equal((await send('tools/list',{}, {Origin:'https://notes.example.org/evil'})).status,403)
  const init=await (await send('initialize',{protocolVersion:'2025-11-25'})).json()
  assert.equal(init.result.protocolVersion,'2025-11-25')
  const list=await (await send('tools/list')).json()
  assert.deepEqual(list.result.tools.map(t=>t.name),['search_notes','read_note','list_notes'])
  const result=await (await send('tools/call',{name:'read_note',arguments:{id:note.id}})).json()
  assert.equal(JSON.parse(result.result.content[0].text).text,note.text)
  const found=await (await send('tools/call',{name:'search_notes',arguments:{query:'сон'}})).json()
  assert.equal(JSON.parse(found.result.content[0].text).notes[0].id,note.id)
  assert.equal((await send('tools/call',{name:'delete_note',arguments:{id:note.id}})).status,200)
  assert.equal((await (await send('tools/call',{name:'delete_note',arguments:{id:note.id}})).json()).error.code,-32602)
  const version='2026-07-28',meta={'io.modelcontextprotocol/protocolVersion':version,'io.modelcontextprotocol/clientInfo':{name:'test',version:'1'},'io.modelcontextprotocol/clientCapabilities':{}}
  const modernHeaders={'MCP-Protocol-Version':version,'Mcp-Method':'server/discover'}
  const discover=await (await send('server/discover',{_meta:meta},modernHeaders)).json()
  assert.ok(discover.result.supportedVersions.includes(version))
  assert.equal((await send('tools/list',{_meta:meta},modernHeaders)).status,400)
  const modern=await (await send('tools/call',{_meta:meta,name:'read_note',arguments:{id:note.id}},
    {'MCP-Protocol-Version':version,'Mcp-Method':'tools/call','Mcp-Name':'read_note'})).json()
  assert.equal(modern.result.resultType,'complete')
  assert.equal(JSON.parse(modern.result.content[0].text).id,note.id)
  const modernList=await (await send('tools/list',{_meta:meta},{'MCP-Protocol-Version':version,'Mcp-Method':'tools/list'})).json()
  assert.equal(modernList.result.resultType,'complete')
  assert.equal(modernList.result.tools.length,3)
  assert.equal(list.result.resultType,undefined)
  assert.equal((await api('/mcp','GET',undefined,mcpToken)).status,405)
  assert.equal((await api('/mcp','POST',{jsonrpc:'2.0',method:'notifications/initialized'},mcpToken)).status,202)
})

test('accept only explicit metadata; preserve the original source and reject ambiguous links',()=>{
  assert.deepEqual(linksOf('[[Цель|подпись]] и [[Другая#Раздел|ещё]]'), ['Цель','Другая'])
  const original='# Old\n\nBody\n\n#existing\n'
  assert.equal(applyProposal(original,{title:'$&',tags:['existing','new'],category:'idea'}),'# $&\n\nBody\n\n#existing\n\n#new #type-idea\n')
  assert.equal(applyProposal(original,{}),original)
  assert.equal(applyProposal(original,{tags:['existing']}),original)
  const fence='~~~\n# untouched\n'
  assert.equal(applyProposal(fence,{tags:['tag']}),'#tag\n\n'+fence)
  assert.throws(()=>applyProposal(original,{title:'bad\nheader'}))
  assert.throws(()=>applyProposal(original,{tags:['not a tag']}))
  assert.throws(()=>appendLink(original,'same',['Same','same'],[]))
  assert.equal(appendLink(original,'Target',['Target'],[]),'[[Target]]\n\n'+original)
  assert.equal(appendLink(original,'Target',['Target'],['target']),original)
})


test('metadata scanner protects long fences, invalid closing markers, inline code and code examples',()=>{
  const ticks=String.fromCharCode(96)
  const source=[ticks.repeat(4)+'js','# Fake','#type-task [[Fake]]','- [ ] Fake',ticks.repeat(3),
    ticks.repeat(4)+'not a closing fence','# Still fake',ticks.repeat(4),
    '# Real','Body '+ticks+'#fake [[Fake]]'+ticks+' #real [[Target]]','## Section',
    '    # Indented','    #fake [[Fake]]','- [ ] Real task','#type-task'].join('\n')
  assert.equal(titleOf(source),'Real')
  assert.deepEqual(tagsOf(source),['real','type-task'])
  assert.deepEqual(linksOf(source),['Target'])
  assert.deepEqual(scan(source).prose.filter(x=>x.line.startsWith('- [ ]')).map(x=>x.line),['- [ ] Real task'])
  const changed=applyProposal(source,{title:'New $&',category:'idea',tags:['REAL','new']})
  assert.equal(titleOf(changed),'New $&')
  assert.ok(changed.includes('#type-task [[Fake]]'))
  assert.deepEqual(tagsOf(changed),['real','new','type-idea'])
  assert.equal(renameHeading('#\nNot a heading','Title'),'# Title\n\n#\nNot a heading')
  const open=ticks.repeat(4)+'\n# code\n'+ticks.repeat(3)+'\n'
  assert.equal(applyProposal(open,{tags:['tag']}),'#tag\n\n'+open)
})


test('summary requires explicit consent and uses the same privacy routing and bounded content',async t=>{
  const {api,add,calls,setOverride}=await fixture(t)
  const n=await add('# Long\n'+'🧠'.repeat(13000))
  const input={id:n.id,revision:n.revision}
  assert.equal((await api('/api/summary','POST',input)).status,400)
  assert.equal(calls.length,0)
  setOverride(()=>Response.json({choices:[{message:{content:'Short summary'}}]}))
  const summary=await (await api('/api/summary','POST',{...input,consent:true})).json()
  assert.deepEqual(summary,{summary:'Short summary',truncated:true})
  assert.equal(Array.from(calls[0].body.messages[1].content).length,12000)
  assert.deepEqual(calls[0].body.provider,{data_collection:'deny',zdr:true})
  setOverride(()=>new Response('x'.repeat(4*1024*1024+1)))
  assert.equal((await api('/api/summary','POST',{...input,consent:true})).status,502)
  setOverride(()=>Response.json({choices:[{message:{content:''}}]}))
  assert.equal((await api('/api/summary','POST',{...input,consent:true})).status,502)
  const current=(await (await api('/api/notes')).json()).notes[0]
  assert.equal(current.text,n.text)
})

test('client validates proposed actions and never hides tasks inside open code fences',async()=>{
  const {validatePlans,appendSuggestedTask}=await import('../web/knowledge.mjs')
  const source={id:'a',base:'revision',text:'# План\n\nПозвонить врачу'}
  const valid={id:'a',revision:'revision',items:[{kind:'task',title:'Позвонить',quote:'Позвонить врачу'}]}
  assert.deepEqual(validatePlans(source,valid),[{kind:'task',title:'Позвонить',quote:'Позвонить врачу'}])
  assert.throws(()=>validatePlans(source,{...valid,revision:'old'}),/редакц/)
  assert.throws(()=>validatePlans(source,{...valid,items:[{...valid.items[0],quote:'не было'}]}),/исходной/)
  assert.throws(()=>validatePlans(source,{...valid,items:[{...valid.items[0],title:'a\n- [ ] injected'}]}),/исходной/)
  const updated=appendSuggestedTask(source.text,'Позвонить')
  assert.ok(updated.startsWith(source.text)&&updated.endsWith('- [ ] Позвонить\n'))
  assert.equal(appendSuggestedTask(updated,'Позвонить'),updated)
  const windows='# План\r\n\r\n- [ ] Позвонить\r\n'
  assert.equal(appendSuggestedTask(windows,'Позвонить'),windows)
  assert.throws(()=>appendSuggestedTask('# Код\n\n```\nпример','Действие'),/блок кода/)
})
