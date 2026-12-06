import test from 'node:test'
import assert from 'node:assert/strict'
import {spawnSync} from 'node:child_process'
import {explicitTimes,explicitIntervals,hasTimeRange,hasDurationHint,calendarDescription,makeIcs,googleCalendarUrl,toLocalInput,fromLocalInput} from '../web/calendar.mjs'

test('only unambiguous valid explicit dates are used without inventing fields',()=>{
  assert.equal(explicitTimes('8 марта 2026 года, полдень').length,1)
  assert.equal(explicitTimes('2026-03-08T12:00Z')[0],Date.parse('2026-03-08T12:00Z'))
  assert.equal(explicitTimes('2026-03-08 12:00 UTC')[0],Date.parse('2026-03-08T12:00Z'))
  assert.equal(explicitTimes('2026-03-08 12:00 UTC+03').length,0)
  assert.equal(explicitTimes('2026-03-08 12:00 MSK').length,0)
  assert.equal(explicitTimes('8 марта 2026 года, полдень UTC').length,0)
  assert.equal(explicitTimes('```\n2026-03-08 12:00\n```').length,0)
  assert.equal(explicitTimes('`2026-03-08 12:00`').length,0)
  assert.equal(explicitTimes('2026-03-08T12:00+03:00')[0],Date.parse('2026-03-08T09:00Z'))
  for(const value of ['2026-02-31 12:00','8 марта в 12:00','2026-03-08','2026-03-08T12:00+14:30'])assert.equal(explicitTimes(value).length,0,value)
  assert.equal(explicitTimes('2026-03-08 12:00 и 2026-03-09 15:30').length,2)
  const interval=explicitIntervals('Встреча 2026-03-08 12:00–13:30')[0]
  assert.equal(interval.end-interval.start,90*60*1000)
  assert.equal(explicitIntervals('8 марта 2026 года, 12:00 до 13:30')[0].end-interval.start,90*60*1000)
  assert.equal(explicitIntervals('2026-03-08 23:00–01:00').length,0)
  assert.equal(hasTimeRange('2026-03-08 23:00–01:00'),true)
  assert.equal(hasTimeRange('`12:00–13:30`'),false)
  assert.equal(hasTimeRange('12:00 to 13:30'),true)
  assert.equal(hasTimeRange('8 марта 2026 года, полдень до 14:00'),true)
  assert.equal(hasTimeRange('2026-03-08 12:00 до 14'),true)
  assert.equal(hasDurationHint('Встреча на 2 часа'),true)
  assert.equal(hasDurationHint('Встреча длится 2 часа'),true)
  assert.equal(hasDurationHint('Встреча на полчаса'),true)
  assert.equal(hasDurationHint('Встреча длится 2 ч.'),true)
  assert.equal(hasDurationHint('event lasts 2 days'),true)
  assert.equal(hasDurationHint('meeting for half an hour'),true)
  assert.equal(hasDurationHint('`на 2 часа`'),false)
  assert.equal(explicitIntervals('2026-03-08 12:00 to 13:30')[0].end-interval.start,90*60*1000)
  assert.equal(hasTimeRange('2026-03-08T12:00-03:00'),false)
  assert.equal(hasTimeRange('2026-03-08T12:00Z–2026-03-08T13:30Z'),true)
  assert.equal(explicitIntervals('2026-03-08T12:00-14:00').length,0)
  const value=explicitTimes('2026-03-08 12:00')[0]
  assert.equal(fromLocalInput(toLocalInput(value)),value)
  assert.equal(fromLocalInput('2026-02-31T12:00'),null)
})
test('calendar export preserves content and omits generated private metadata',()=>{
  const metadata='<!-- moroshka-keep-json-base64: c2VjcmV0 -->'
  const id='a'.repeat(64), photo='<!-- moroshka-photo: '+id+' -->', source=metadata+'\n'+photo+'\n\n# Тема\n\n[Вложение: файл.pdf](moroshka-asset:'+id+')\n\n```\n'+metadata+'\n```'
  const description=calendarDescription(source)
  assert.ok(description.startsWith('# Тема'))
  assert.ok(description.includes('Вложение: файл.pdf'))
  assert.ok(!description.includes(id))
  assert.ok(!description.includes('moroshka-photo'))
  assert.equal(description.split(metadata).length,2)
  const ics=makeIcs({title:'Встреча, проект; тест\\',description:'Строка 1\nBEGIN:VEVENT',start:Date.parse('2026-03-08T12:00Z'),uid:'12345678',now:Date.parse('2026-01-01T00:00Z')})
  assert.match(ics,/DTSTART:20260308T120000Z\r\nDTEND:20260308T130000Z/)
  const longer=makeIcs({title:'Встреча',description:'',start:Date.parse('2026-03-08T12:00Z'),end:Date.parse('2026-03-08T13:30Z'),uid:'12345678'})
  assert.match(longer,/DTEND:20260308T133000Z/)
  assert.throws(()=>makeIcs({title:'Встреча',description:'',start:1,end:1,uid:'12345678'}),/время/)
  assert.ok(ics.includes('SUMMARY:Встреча\\, проект\\; тест\\\\'))
  assert.ok(ics.includes('Строка 1\\nBEGIN:VEVENT'))
  assert.equal(ics.split('BEGIN:VEVENT').length,3) // the second occurrence is escaped in DESCRIPTION
  assert.ok(ics.split('\r\n').every(line=>new TextEncoder().encode(line).length<=75))
  const url=new URL(googleCalendarUrl({title:'Проверка',description:'Пример',start:Date.parse('2026-03-08T12:00Z')}))
  assert.equal(url.origin,'https://calendar.google.com')
  assert.equal(url.searchParams.get('dates'),'20260308T120000Z/20260308T130000Z')
  assert.equal(url.searchParams.get('details'),'Пример')
  const longerUrl=new URL(googleCalendarUrl({title:'Встреча',description:'',start:Date.parse('2026-03-08T12:00Z'),end:Date.parse('2026-03-08T13:30Z')}))
  assert.equal(longerUrl.searchParams.get('dates'),'20260308T120000Z/20260308T133000Z')
})

test('oversized Google links fail explicitly instead of dropping note content',()=>{
  assert.throws(()=>googleCalendarUrl({title:'Длинная заметка',description:'я'.repeat(5000),start:Date.parse('2026-03-08T12:00Z')}),/слишком велика/)
})


test('DST gaps and repeated local times are not guessed',()=>{
  const moduleUrl=new URL('../web/calendar.mjs',import.meta.url).href
  const script=`import {explicitTimes,fromLocalInput} from ${JSON.stringify(moduleUrl)};
    if(fromLocalInput('2026-03-08T02:30')!==null)process.exit(1);
    if(fromLocalInput('2026-11-01T01:30')!==null)process.exit(2);
    if(explicitTimes('2026-11-01 01:30').length!==0)process.exit(3);
    if(explicitTimes('2026-11-01T01:30-04:00')[0]!==Date.parse('2026-11-01T05:30:00Z'))process.exit(4);`
  const child=spawnSync(process.execPath,['--input-type=module','-e',script],{env:{...process.env,TZ:'America/New_York'},encoding:'utf8'})
  assert.equal(child.status,0,child.stderr)
})
