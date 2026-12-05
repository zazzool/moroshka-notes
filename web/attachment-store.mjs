import {attachmentId,attachmentRefs,maxAttachmentBytes} from './attachment-format.mjs'
import {imageHash,toBase64} from './media-store.mjs'
export function decodeAttachment(data){
  if(typeof data!=='string'||!data.length||data.length>Math.ceil(maxAttachmentBytes/3)*4||!/^[A-Za-z0-9+/]+={0,2}$/.test(data))throw Error('Некорректное вложение')
  const bytes=Uint8Array.from(atob(data),c=>c.charCodeAt(0))
  if(!bytes.length||bytes.length>maxAttachmentBytes||toBase64(bytes)!==data)throw Error('Некорректное вложение')
  return bytes
}
export async function verifyAttachment(id,bytes){
  if(!attachmentId.test(id)||!bytes.length||bytes.length>maxAttachmentBytes||await imageHash(bytes)!==id)throw Error('Контрольная сумма вложения не совпадает')
  return bytes
}
let database
function db(){
  if(!database)database=new Promise((resolve,reject)=>{
    const req=indexedDB.open('moroshka-attachments-v1',1)
    req.onupgradeneeded=()=>req.result.createObjectStore('files')
    req.onsuccess=()=>{req.result.onversionchange=()=>{req.result.close();database=null};resolve(req.result)}
    req.onerror=()=>reject(req.error)
  }).catch(error=>{database=null;throw error})
  return database
}
async function transaction(mode,action){
  const database=await db()
  return new Promise((resolve,reject)=>{
    const tx=database.transaction('files',mode), req=action(tx.objectStore('files'))
    tx.oncomplete=()=>resolve(req.result)
    tx.onabort=()=>reject(tx.error||req.error||Error('Не удалось сохранить вложение'))
    tx.onerror=()=>{}
  })
}
export async function getAttachment(id){
  if(!attachmentId.test(id))throw Error('Некорректное вложение')
  const value=await transaction('readonly',store=>store.get(id))
  return value===undefined?null:verifyAttachment(id,new Uint8Array(value))
}
export async function saveAttachment(bytes,id=null){
  id=id||await imageHash(bytes)
  await verifyAttachment(id,bytes);await transaction('readwrite',store=>store.put(bytes,id));return id
}
export async function pullAttachments(text,api,checkpoint=()=>{}){
  for(const id of [...new Set(attachmentRefs(text).map(ref=>ref.id))]){
    checkpoint();if(await getAttachment(id))continue
    const result=await api('/api/assets/'+id);checkpoint()
    if(result.id!==id)throw Error('Получено другое вложение')
    const bytes=await verifyAttachment(id,decodeAttachment(result.data));checkpoint();await saveAttachment(bytes,id)
  }
}
export async function pushAttachments(text,api,checkpoint=()=>{}){
  const ids=[...new Set(attachmentRefs(text).map(ref=>ref.id))]
  if(!ids.length)return
  if(ids.length>128)throw Error('Не более 128 вложений в заметке')
  checkpoint();const result=await api('/api/assets/missing','POST',{ids});checkpoint()
  if(!Array.isArray(result.missing)||new Set(result.missing).size!==result.missing.length||result.missing.some(id=>!ids.includes(id)))throw Error('Некорректный ответ хранилища вложений')
  for(const id of result.missing){
    const bytes=await getAttachment(id);if(!bytes)throw Error('Не найден локальный файл вложения')
    checkpoint();const stored=await api('/api/assets/'+id,'PUT',{data:toBase64(bytes)});checkpoint()
    if(stored.id!==id)throw Error('Вложение не подтверждено сервером')
  }
}
