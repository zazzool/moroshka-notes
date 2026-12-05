import {scan,maskInlineCode} from './markdown.mjs'
import {stripImages,setCompleted} from './media-format.mjs'
import {attachmentRefs} from './attachment-format.mjs'

const months=['января','февраля','марта','апреля','мая','июня','июля','августа','сентября','октября','ноября','декабря']
function partsValid(y,m,d,h,minute,second=0){
  if(y<1000||y>9999||m<1||m>12||d<1||h>23||minute>59||second>59)return false
  const v=new Date(Date.UTC(y,m-1,d,h,minute,second))
  return v.getUTCFullYear()===y&&v.getUTCMonth()===m-1&&v.getUTCDate()===d
}
function localTime(y,m,d,h,minute){
  if(!partsValid(y,m,d,h,minute))return null
  const v=new Date(y,m-1,d,h,minute,0,0)
  return v.getFullYear()===y&&v.getMonth()===m-1&&v.getDate()===d&&v.getHours()===h&&v.getMinutes()===minute?v.getTime():null
}
// Only explicit dates and times; an absent year, date or time is never invented.
export function explicitTimes(text){
  text=scan(text).prose.map(({line})=>maskInlineCode(line)).join('\n')
  const result=[]
  for(const match of text.matchAll(/(?<![0-9])(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2}))?(Z|[+-]\d{2}:\d{2})(?![0-9])/g)){
    const [,ys,ms,ds,hs,ns,ss='0',zone]=match, [y,m,d,h,n,sec]=[ys,ms,ds,hs,ns,ss].map(Number)
    if(!partsValid(y,m,d,h,n,sec))continue
    if(zone!=='Z'){const zh=Number(zone.slice(1,3)),zm=Number(zone.slice(4,6));if(zh>14||zm>59||(zh===14&&zm!==0))continue}
    const time=Date.parse(match[0]);if(Number.isFinite(time))result.push(time)
  }
  for(const match of text.matchAll(/(?<![0-9])(\d{4}-\d{2}-\d{2}|\d{2}\.\d{2}\.\d{4})[ T](\d{2}):(\d{2})\s*(?:UTC|GMT)\b(?!\s*[+\-\d])/giu)){
    const [a,b,c]=match[1].split(/[-.]/).map(Number), [y,m,d]=match[1].includes('-')?[a,b,c]:[c,b,a]
    const h=Number(match[2]),n=Number(match[3]);if(partsValid(y,m,d,h,n))result.push(Date.UTC(y,m-1,d,h,n))
  }
  for(const match of text.matchAll(/(?<![0-9])(\d{4}-\d{2}-\d{2}|\d{2}\.\d{2}\.\d{4})[ T](\d{2}):(\d{2})(?![0-9:+Zz-])(?!\s*(?:UTC|GMT|MSK|PST|PDT|EST|EDT|CET|CEST|EET|EEST)\b)/giu)){
    const [a,b,c]=match[1].split(/[-.]/).map(Number), [y,m,d]=match[1].includes('-')?[a,b,c]:[c,b,a]
    const time=localTime(y,m,d,Number(match[2]),Number(match[3]));if(time!==null)result.push(time)
  }
  for(const match of text.matchAll(/(?<![0-9])(\d{1,2})\s+(января|февраля|марта|апреля|мая|июня|июля|августа|сентября|октября|ноября|декабря)\s+(\d{4})(?:\s+года)?\s*(?:,|в)\s*(полдень|\d{1,2}:\d{2})(?![0-9:+Zz-])(?!\s*(?:UTC|GMT|MSK|PST|PDT|EST|EDT|CET|CEST|EET|EEST)\b)/giu)){
    const time=match[4].toLowerCase()==='полдень'?[12,0]:match[4].split(':').map(Number)
    const value=localTime(Number(match[3]),months.indexOf(match[2].toLowerCase())+1,Number(match[1]),time[0],time[1]);if(value!==null)result.push(value)
  }
  return [...new Set(result)].slice(0,11)
}
export function calendarDescription(text){
  const source=setCompleted(stripImages(text),false), {lines,prose}=scan(source)
  const refs=new Map(attachmentRefs(source).map(({id,name})=>['[Вложение: '+name+'](moroshka-asset:'+id+')','Вложение: '+name]))
  const visible=new Set(prose.map(({index})=>index))
  return lines.map((line,index)=>{
    if(!visible.has(index))return line
    if(/^<!-- moroshka-(?:import-path|keep-json|evernote-json)-base64: [A-Za-z0-9+/=]+ -->\r?$/.test(line))return null
    return refs.get(line.trim())||line
  }).filter(line=>line!==null).join('\n').trim()
}
function escapeText(value){return String(value).replace(/\\/g,'\\\\').replace(/\r\n|\r|\n/g,'\\n').replace(/;/g,'\\;').replace(/,/g,'\\,')}
function utc(value){
  const date=new Date(value)
  if(!Number.isFinite(date.getTime())||date.getUTCFullYear()<1000||date.getUTCFullYear()>9999)throw Error('Некорректная дата')
  return date.toISOString().replace(/[-:]/g,'').replace(/\.\d{3}Z$/,'Z')
}
function fold(line){
  const encoder=new TextEncoder();let current='',bytes=0,result=''
  for(const char of line){
    const len=encoder.encode(char).length
    if(bytes+len>75){result+=current+'\r\n';current=' ';bytes=1}
    current+=char;bytes+=len
  }
  return result+current
}
export function makeIcs({title,description,start,uid,now=Date.now()}){
  if(typeof title!=='string'||!title.trim()||title.length>512||typeof description!=='string'||description.length>512*1024||typeof uid!=='string'||!/^[a-zA-Z0-9-]{8,100}$/.test(uid))throw Error('Некорректное событие')
  if(!Number.isFinite(start)||!Number.isFinite(start+3600000))throw Error('Некорректное время')
  const lines=['BEGIN:VCALENDAR','VERSION:2.0','PRODID:-//Moroshka Notes//Calendar//RU','CALSCALE:GREGORIAN','METHOD:PUBLISH',
    'BEGIN:VEVENT','UID:'+uid+'@moroshka.notes','DTSTAMP:'+utc(now),'DTSTART:'+utc(start),'DTEND:'+utc(start+3600000),
    'SUMMARY:'+escapeText(title),'DESCRIPTION:'+escapeText(description),'END:VEVENT','END:VCALENDAR']
  return lines.map(fold).join('\r\n')+'\r\n'
}
export function googleCalendarUrl({title,description,start}){
  if(!Number.isFinite(start))throw Error('Некорректное время')
  const url=new URL('https://calendar.google.com/calendar/render')
  url.search=new URLSearchParams({action:'TEMPLATE',text:title,dates:utc(start)+'/'+utc(start+3600000),details:description}).toString()
  if(url.href.length>7000)throw Error('Заметка слишком велика для ссылки Google. Выберите файл .ics.')
  return url.href
}
export function toLocalInput(timestamp){
  const d=new Date(timestamp),pad=n=>String(n).padStart(2,'0')
  if(!Number.isFinite(d.getTime()))throw Error('Некорректная дата')
  return `${d.getFullYear()}-${pad(d.getMonth()+1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`
}
export function fromLocalInput(value){
  const m=String(value).match(/^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})$/)
  return m?localTime(...m.slice(1).map(Number)):null
}
