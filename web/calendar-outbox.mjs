// A durable device-local queue. The CalDAV password never enters this database.
const databaseName='moroshka-calendar-outbox-v1', storeName='events', limit=128
let database
function db(){
  if(!database)database=new Promise((resolve,reject)=>{
    const request=indexedDB.open(databaseName,1)
    request.onupgradeneeded=()=>request.result.createObjectStore(storeName,{keyPath:'key'})
    request.onsuccess=()=>{request.result.onversionchange=()=>{request.result.close();database=null};resolve(request.result)}
    request.onerror=()=>reject(request.error)
    request.onblocked=()=>reject(Error('Не удалось открыть очередь календаря'))
  }).catch(error=>{database=null;throw error})
  return database
}
function valid(event){
  return event&&typeof event.noteId==='string'&&/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(event.noteId)&&
    typeof event.configRevision==='string'&&event.configRevision.length>0&&event.configRevision.length<=100&&
    typeof event.collection==='string'&&event.collection.length>0&&event.collection.length<=2048&&
    typeof event.title==='string'&&event.title.trim()===event.title&&event.title.length>0&&event.title.length<=512&&!/[\u0000-\u001f\u007f]/u.test(event.title)&&
    typeof event.text==='string'&&new TextEncoder().encode(event.text).length<=512*1024&&
    Number.isSafeInteger(event.start)&&Number.isSafeInteger(event.end)&&event.end>event.start&&
    (event.copyNonce===undefined||(typeof event.copyNonce==='string'&&/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(event.copyNonce)))
}
export async function enqueueEvent(event){
  if(!valid(event))throw Error('Не удалось подготовить событие для очереди')
  const key=JSON.stringify([event.configRevision,event.noteId,event.title,event.start,event.end,event.copyNonce||''])
  const database=await db()
  return new Promise((resolve,reject)=>{
    const tx=database.transaction(storeName,'readwrite'), store=tx.objectStore(storeName)
    let already=false,reason=null
    const lookup=store.get(key)
    lookup.onsuccess=()=>{
      if(lookup.result){already=true;return}
      const count=store.count()
      count.onsuccess=()=>{
        if(count.result>=limit){reason=Error('Очередь календаря заполнена. Проверьте ранее сохранённые события.');tx.abort();return}
        const entry={key,noteId:event.noteId,configRevision:event.configRevision,collection:event.collection,
          title:event.title,text:event.text,start:event.start,end:event.end,createdAt:Date.now(),error:null}
        if(event.copyNonce!==undefined)entry.copyNonce=event.copyNonce
        store.add(entry)
      }
    }
    tx.oncomplete=()=>resolve({key,already})
    tx.onabort=()=>reject(reason||tx.error||Error('Не удалось сохранить событие в очередь'))
    tx.onerror=()=>{}
  })
}
export async function listEvents(){
  const database=await db()
  return new Promise((resolve,reject)=>{
    const tx=database.transaction(storeName,'readonly'),request=tx.objectStore(storeName).getAll()
    tx.oncomplete=()=>resolve(request.result.sort((a,b)=>a.createdAt-b.createdAt||a.key.localeCompare(b.key)))
    tx.onabort=()=>reject(tx.error||Error('Не удалось открыть очередь календаря'));tx.onerror=()=>{}
  })
}
export async function removeEvent(key){
  const database=await db()
  return new Promise((resolve,reject)=>{
    const tx=database.transaction(storeName,'readwrite');tx.objectStore(storeName).delete(key)
    tx.oncomplete=()=>resolve();tx.onabort=()=>reject(tx.error||Error('Не удалось обновить очередь'));tx.onerror=()=>{}
  })
}
export async function markEventError(key,message){
  const database=await db()
  return new Promise((resolve,reject)=>{
    const tx=database.transaction(storeName,'readwrite'),store=tx.objectStore(storeName),request=store.get(key)
    request.onsuccess=()=>{if(request.result)store.put({...request.result,error:message===null?null:String(message).slice(0,300)})}
    tx.oncomplete=()=>resolve();tx.onabort=()=>reject(tx.error||Error('Не удалось обновить очередь'));tx.onerror=()=>{}
  })
}
