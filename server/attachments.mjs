import {mkdirSync,readFileSync,writeFileSync,renameSync,rmSync,existsSync} from 'node:fs'
import {join} from 'node:path'
import {createHash,randomUUID} from 'node:crypto'
import {ApiError} from './vault.mjs'
import {attachmentId,attachmentRefs,maxAttachmentBytes} from '../web/attachment-format.mjs'
const hash=bytes=>createHash('sha256').update(bytes).digest('hex')
export function openAttachments(dir){
  const folder=join(dir,'attachments-v1')
  function file(id){
    if(typeof id!=='string'||!attachmentId.test(id))throw new ApiError(400,'Некорректный идентификатор вложения')
    return join(folder,id+'.bin')
  }
  function exists(id){return existsSync(file(id))}
  function read(id){
    try{
      const bytes=readFileSync(file(id))
      if(!bytes.length||bytes.length>maxAttachmentBytes||hash(bytes)!==id)throw new ApiError(500,'Повреждено вложение')
      return bytes
    }catch(error){if(error.code==='ENOENT')throw new ApiError(404,'Вложение не найдено');throw error}
  }
  function missing(ids){
    if(!Array.isArray(ids)||ids.length>128||new Set(ids).size!==ids.length)throw new ApiError(400,'Ожидается до 128 разных вложений')
    return ids.filter(id=>!exists(id))
  }
  function put(id,data){
    const path=file(id)
    if(typeof data!=='string'||!data.length||data.length>Math.ceil(maxAttachmentBytes/3)*4||!/^[A-Za-z0-9+/]+={0,2}$/.test(data))throw new ApiError(400,'Некорректное вложение')
    const bytes=Buffer.from(data,'base64')
    if(!bytes.length||bytes.length>maxAttachmentBytes||bytes.toString('base64')!==data||hash(bytes)!==id)throw new ApiError(400,'Контрольная сумма вложения не совпадает')
    if(exists(id)){read(id);return {id}}
    mkdirSync(folder,{recursive:true,mode:0o700})
    const tmp=path+'.'+randomUUID()+'.tmp'
    try{writeFileSync(tmp,bytes,{mode:0o600,flag:'wx',flush:true});renameSync(tmp,path)}
    finally{rmSync(tmp,{force:true})}
    return {id}
  }
  function checkRefs(text){
    if(typeof text!=='string')return
    const refs=[...new Set(attachmentRefs(text).map(ref=>ref.id))]
    if(refs.length>128)throw new ApiError(400,'Не более 128 вложений в заметке')
    if(refs.some(id=>!exists(id)))throw new ApiError(409,'Сначала загрузите вложения заметки')
  }
  return {read,put,missing,checkRefs}
}
