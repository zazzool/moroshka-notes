// A portable metadata comment, carried with the Markdown through sync and backup.
const prefix=/^((?:!\[Фото\]\(moroshka-media:[0-9a-f]{64}\)\n)+\n)?(<!-- moroshka:completed -->\n\n)?/
const maxTimestamp=253402300799999
const marker=/^<!-- moroshka-note: created=(0|[1-9]\d{0,15}) pinned=([01]) favorite=([01]) -->\n\n/
export function noteInfo(text){
  const at=text.match(prefix)[0].length, match=text.slice(at).match(marker)
  if(!match)return {created:0,pinned:false,favorite:false}
  const created=Number(match[1])
  if(!Number.isSafeInteger(created)||created>maxTimestamp)return {created:0,pinned:false,favorite:false}
  return {created,pinned:match[2]==='1',favorite:match[3]==='1'}
}
export function hasNoteInfo(text){
  const at=text.match(prefix)[0].length, match=text.slice(at).match(marker)
  return !!match && Number.isSafeInteger(Number(match[1])) && Number(match[1])<=maxTimestamp
}
export function withoutNoteInfo(text){
  const at=text.match(prefix)[0].length,match=text.slice(at).match(marker)
  return match&&Number.isSafeInteger(Number(match[1]))&&Number(match[1])<=maxTimestamp?text.slice(0,at)+text.slice(at+match[0].length):text
}
export function setNoteInfo(text,info){
  const created=info.created
  if(!Number.isSafeInteger(created)||created<0||created>maxTimestamp||typeof info.pinned!=='boolean'||typeof info.favorite!=='boolean')throw Error('Некорректные данные заметки')
  const clean=withoutNoteInfo(text),at=clean.match(prefix)[0].length
  const value=`<!-- moroshka-note: created=${created} pinned=${info.pinned?1:0} favorite=${info.favorite?1:0} -->\n\n`
  return clean.slice(0,at)+value+clean.slice(at)
}
