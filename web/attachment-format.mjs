import {scan} from './markdown.mjs'
export const maxAttachmentBytes=8*1024*1024
export const attachmentId=/^[0-9a-f]{64}$/
const reference=/^\[Вложение: ([^\]\r\n]{1,160})\]\(moroshka-asset:([0-9a-f]{64})\)[ \t]*\r?$/
export function attachmentRefs(text){
  const result=[], seen=new Set()
  for(const {line} of scan(text).prose){
    const m=line.match(reference)
    if(m){const key=m[2]+'\n'+m[1];if(!seen.has(key)){seen.add(key);result.push({id:m[2],name:m[1]})}}
  }
  return result
}
export function attachmentDeclaration(id,name){
  if(!attachmentId.test(id))throw Error('Некорректный идентификатор вложения')
  const safe=String(name).split(/[\\/]/).pop().replace(/[\]\r\n\x00-\x1f\x7f]/g,'_').trim().slice(0,160)||'файл'
  return `[Вложение: ${safe}](moroshka-asset:${id})`
}
