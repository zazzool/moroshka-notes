// Metadata proposals are never an automatic rewrite. Preserve the source except
// the explicitly accepted heading, append (or prefix) only validated tags.
import { addTags, removeTags, renameHeading, tagName, scan } from './markdown.mjs'
import {noteInfo,hasNoteInfo,withoutNoteInfo,setNoteInfo} from './note-info.mjs'
const tagPattern=tagName
export const categoryLabels={note:'Заметка',task:'Задача',idea:'Идея',project:'Проект',reference:'Материал'}
export function applyProposal(text,{title=null,tags=[],category=null}={}){
  if(title!==null&&(typeof title!=='string'||!title.trim()||title.length>120||/[\u0000-\u001f]/u.test(title)))throw Error('Некорректный заголовок')
  if(!Array.isArray(tags)||tags.length>8||tags.some(t=>typeof t!=='string'||!tagPattern.test(t))||
     (category!==null&&!Object.hasOwn(categoryLabels,category)))throw Error('Некорректные метаданные')
  const info=hasNoteInfo(text)?noteInfo(text):null
  text=withoutNoteInfo(text)
  let result=title===null?text:renameHeading(text,title)
  if(category!==null){
    const desired='type-'+category
    const managed=new Set(Object.keys(categoryLabels).map(k=>'type-'+k))
    result=removeTags(result,t=>managed.has(t.toLocaleLowerCase())&&t.toLocaleLowerCase()!==desired)
  }
  const acceptedTags=category===null?tags:tags.filter(t=>!Object.hasOwn(categoryLabels,t.toLocaleLowerCase().replace(/^type-/,''))||!t.toLocaleLowerCase().startsWith('type-'))
  result=addTags(result,[...acceptedTags,...(category===null?[]:['type-'+category])])
  if(info)result=setNoteInfo(result,info)
  if(new TextEncoder().encode(result).length>512*1024)throw Error('Предел одной заметки — 512 КиБ')
  return result
}
export function appendLink(text,target,allTitles,existing){
  if(typeof target!=='string'||!target.trim()||/[\[\]\r\n\u0000-\u001f]/u.test(target))throw Error('Название нельзя использовать в вики-ссылке')
  const norm=s=>s.trim().toLocaleLowerCase()
  if(allTitles.filter(t=>norm(t)===norm(target)).length!==1)throw Error('Название неоднозначно; сначала переименуйте заметку')
  if(existing.some(t=>norm(t)===norm(target)))return text
  // Prefixing the link keeps it outside a possibly unclosed code fence.
  const info=hasNoteInfo(text)?noteInfo(text):null
  const content='[['+target+']]\n\n'+withoutNoteInfo(text)
  const updated=info?setNoteInfo(content,info):content
  if(new TextEncoder().encode(updated).length>512*1024)throw Error('Предел одной заметки — 512 КиБ')
  return updated
}
// A provider response is untrusted until it is tied to the exact local note.
export function validatePlans(source,result){
  if(!result||result.id!==source.id||result.revision!==source.base||!Array.isArray(result.items)||result.items.length>10)throw Error('Получена другая редакция заметки')
  return result.items.map(item=>{
    if(!item||!['task','event'].includes(item.kind)||typeof item.title!=='string'||!item.title.trim()||item.title.length>160||/[\u0000-\u001f\u007f]/u.test(item.title)||
       typeof item.quote!=='string'||!item.quote.trim()||item.quote.length>1000||!source.text.includes(item.quote))throw Error('Предложение не соответствует исходной заметке')
    return {kind:item.kind,title:item.title.trim(),quote:item.quote}
  })
}
export function appendSuggestedTask(text,title){
  if(typeof title!=='string'||!title.trim()||title.length>160||/[\u0000-\u001f\u007f]/u.test(title))throw Error('Некорректная задача')
  const line='- [ ] '+title.trim()
  if(text.split('\n').some(existing=>existing.replace(/\r$/,'')===line))return text
  if(scan(text).openFence)throw Error('Закройте незавершённый блок кода перед добавлением задачи')
  const separator=text.endsWith('\n\n')?'':text.endsWith('\n')?'\n':'\n\n'
  const result=text+separator+line+'\n'
  if(new TextEncoder().encode(result).length>512*1024)throw Error('Предел одной заметки — 512 КиБ')
  return result
}
