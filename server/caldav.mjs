import {lstatSync,readFileSync,writeFileSync,renameSync,rmSync} from 'node:fs'
import {join} from 'node:path'
import {createHash,randomUUID} from 'node:crypto'
import {ApiError,validId} from './vault.mjs'
import {calendarDescription,makeIcs} from '../web/calendar.mjs'

const check=(condition,status,message)=>{if(!condition)throw new ApiError(status,message)}
const maxNoteBytes=512*1024, maxResponseBytes=1024*1024
const metadataHosts=new Set(['169.254.169.254','metadata.google.internal','[fd00:ec2::254]'])
function collectionUrl(value){
  check(typeof value==='string'&&value.length<=2048&&!/[\u0000-\u0020\u007f]/u.test(value),400,'Укажите HTTPS-адрес календаря')
  let url
  try{url=new URL(value)}catch{throw new ApiError(400,'Некорректный адрес календаря')}
  check(url.protocol==='https:'&&!url.username&&!url.password&&!url.search&&!url.hash&&!metadataHosts.has(url.hostname.toLowerCase().replace(/\.$/,'')),400,'Нужен HTTPS-адрес календаря без пароля и параметров')
  check(url.pathname.endsWith('/'),400,'Адрес папки календаря должен заканчиваться на /')
  return url.href
}
function credential(user,password){
  check(typeof user==='string'&&user.trim()===user&&user.length>0&&user.length<=256&&!/[:\u0000-\u001f\u007f]/u.test(user),400,'Некорректное имя пользователя')
  check(typeof password==='string'&&password.length>0&&password.length<=512&&!/[\u0000-\u001f\u007f]/u.test(password),400,'Некорректный пароль приложения')
  return 'Basic '+Buffer.from(user+':'+password,'utf8').toString('base64')
}
async function readBounded(response,limit=maxResponseBytes){
  const reader=response.body?.getReader()
  if(!reader)return ''
  const chunks=[];let size=0
  try{
    while(true){
      const {done,value}=await reader.read();if(done)break
      size+=value.byteLength;check(size<=limit,502,'Слишком большой ответ календаря')
      chunks.push(value)
    }
    return new TextDecoder('utf-8',{fatal:true}).decode(Buffer.concat(chunks,size))
  }catch(error){if(error instanceof ApiError)throw error;throw new ApiError(502,'Не удалось прочитать ответ календаря')}
  finally{await reader.cancel().catch(()=>{});reader.releaseLock()}
}
function hasEventUid(text,expected){
  const unfolded=text.replace(/\r?\n[ \t]/g,''),events=[...unfolded.matchAll(/^BEGIN:VEVENT\r?\n([\s\S]*?)^END:VEVENT\s*$/gim)]
  if(events.length!==1)return false
  const ids=[...events[0][1].matchAll(/^UID(?:;[^:\r\n]*)?:([^\r\n]+)\r?$/gim)]
  return ids.length===1&&ids[0][1]===expected+'@moroshka.notes'
}
export function openCaldav({dir,request=fetch}){
  const file=join(dir,'.caldav-settings-v1.json')
  let current={revision:'none',collection:null,username:null,password:null}, updating=false
  const inFlight=new Map()
  try{
    const stat=lstatSync(file)
    if(!stat.isFile()||stat.size>8192||(stat.mode&0o077)!==0)throw Error('unsafe settings')
    const value=JSON.parse(readFileSync(file,'utf8'))
    if(value.version!==1||typeof value.revision!=='string'||value.revision.length>100)throw Error('invalid settings')
    if(value.collection!==null){collectionUrl(value.collection);credential(value.username,value.password)}
    else if(value.username!==null||value.password!==null)throw Error('invalid empty settings')
    current={revision:value.revision,collection:value.collection,username:value.username,password:value.password}
  }catch(error){if(error.code!=='ENOENT')throw Error('Повреждены или небезопасны настройки календаря; проверьте сервер')}
  const status=()=>({revision:current.revision,configured:!!current.collection,collection:current.collection,username:current.username})
  async function send(url,settings,method,headers={},body){
    try{return await request(url,{method,headers:{Authorization:credential(settings.username,settings.password),...headers},body,
      redirect:'error',signal:AbortSignal.timeout(15000)})}
    catch{throw new ApiError(502,'Не удалось связаться с календарём. Повторить безопасно.')}
  }
  async function verify(settings){
    check(settings.collection,409,'Сначала подключите календарь')
    const body='<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>'
    const response=await send(settings.collection,settings,'PROPFIND',{'Content-Type':'application/xml; charset=utf-8','Depth':'0'},body)
    if(response.status===401||response.status===403){await response.body?.cancel().catch(()=>{});throw new ApiError(400,'Календарь отклонил имя пользователя или пароль')}
    if(response.status!==207){await response.body?.cancel().catch(()=>{});throw new ApiError(400,'Адрес не открылся как календарь CalDAV')}
    const xml=await readBounded(response,65536)
    check(!/<!DOCTYPE|<!ENTITY/i.test(xml)&&/<(?:[\w.-]+:)?calendar(?:\s*\/\s*>|(?:\s[^>]*)?>\s*<\/(?:[\w.-]+:)?calendar\s*>)/i.test(xml)&&/HTTP\/\d(?:\.\d)?\s+200\b/i.test(xml),400,'По этому адресу не найден доступный календарь CalDAV')
    return {valid:true}
  }
  async function update(input){
    check(!updating&&inFlight.size===0,409,'Дождитесь завершения операции с календарём')
    check(input&&input.revision===current.revision,409,'Настройки изменились на другом устройстве. Откройте их снова.')
    check(['replace','remove'].includes(input.action),400,'Выберите действие с календарём')
    updating=true
    try{
      let next={revision:randomUUID(),collection:null,username:null,password:null}
      if(input.action==='replace'){
        next={revision:randomUUID(),collection:collectionUrl(input.collection),username:input.username,password:input.password}
        credential(next.username,next.password);await verify(next)
      }
      check(input.revision===current.revision,409,'Настройки изменились на другом устройстве')
      const tmp=file+'.'+randomUUID()+'.tmp'
      try{writeFileSync(tmp,JSON.stringify({version:1,...next}),{mode:0o600,flag:'wx',flush:true});renameSync(tmp,file)}
      finally{rmSync(tmp,{force:true})}
      current=next;return status()
    }finally{updating=false}
  }
  async function testConnection(){check(!updating,409,'Настройки календаря меняются');return verify({...current})}
  async function add(input){
    check(!updating,409,'Настройки календаря меняются')
    const settings={...current};check(settings.collection,409,'Сначала подключите календарь')
    check(input&&input.configRevision===settings.revision,409,'Настройки календаря изменились. Проверьте назначение события.')
    check(input.copyNonce===undefined||(typeof input.copyNonce==='string'&&validId.test(input.copyNonce)),400,'Некорректный идентификатор копии')
    check(input&&typeof input.noteId==='string'&&validId.test(input.noteId)&&typeof input.text==='string'&&Buffer.byteLength(input.text)<=maxNoteBytes,400,'Некорректная заметка')
    check(typeof input.title==='string'&&input.title.trim().length>0&&input.title.length<=512&&!/[\u0000-\u001f\u007f]/u.test(input.title),400,'Некорректное название события')
    check(Number.isSafeInteger(input.start)&&Number.isSafeInteger(input.end)&&input.end>input.start,400,'Некорректное время события')
    const title=input.title.trim()
    const id=createHash('sha256').update(JSON.stringify(['moroshka-caldav-v1',settings.collection,input.noteId,title,input.start,input.end,input.copyNonce||''])).digest('hex')
    const uri=new URL(id+'.ics',settings.collection).href
    let ics
    try{ics=makeIcs({title,description:calendarDescription(input.text),start:input.start,end:input.end,uid:id})}
    catch{throw new ApiError(400,'Не удалось подготовить событие')}
    if(inFlight.has(id))return inFlight.get(id)
    const operation=(async()=>{
      // Do not rely solely on conditional PUT: some servers mishandle it.
      // Reading first protects edits to a previously created event; the
      // conditional write still protects a concurrent create on compliant servers.
      const previous=await send(uri,settings,'GET',{'Accept':'text/calendar'})
      if(previous.ok){
        const body=await readBounded(previous)
        check(hasEventUid(body,id),409,'Календарь вернул другое событие. Проверьте его вручную.')
        return {id,existing:true,confirmed:true}
      }
      if(previous.status!==404&&previous.status!==410){
        await previous.body?.cancel().catch(()=>{})
        if(previous.status===401||previous.status===403)throw new ApiError(400,'Календарь отклонил доступ. Проверьте настройки.')
        throw new ApiError(502,'Не удалось проверить календарь перед сохранением. Повторить безопасно.')
      }
      await previous.body?.cancel().catch(()=>{})
      let response=null, uncertain=false
      try{response=await send(uri,settings,'PUT',{'Content-Type':'text/calendar; charset=utf-8','If-None-Match':'*'},ics)}
      catch{uncertain=true}
      if(response){
        if(response.status===401||response.status===403){await response.body?.cancel().catch(()=>{});throw new ApiError(400,'Календарь отклонил доступ')}
        if(!response.ok&&response.status!==412){await response.body?.cancel().catch(()=>{});throw new ApiError(502,'Календарь не подтвердил сохранение. Повторить безопасно.')}
        await response.body?.cancel().catch(()=>{})
      }
      let read
      try{read=await send(uri,settings,'GET',{'Accept':'text/calendar'})}
      catch{throw new ApiError(502,'Сохранение не подтверждено. Повторите: дубликат не создастся при поддержке CalDAV.')}
      if(!read.ok){await read.body?.cancel().catch(()=>{});throw new ApiError(502,'Сохранение не подтверждено. Повторите: дубликат не создастся при поддержке CalDAV.')}
      const body=await readBounded(read)
      check(hasEventUid(body,id),409,'Календарь вернул другое событие. Проверьте его вручную.')
      return {id,existing:uncertain||response?.status===412,confirmed:true}
    })()
    inFlight.set(id,operation)
    try{return await operation}finally{inFlight.delete(id)}
  }
  return {status,update,testConnection,add}
}
