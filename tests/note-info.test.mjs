import test from 'node:test'
import assert from 'node:assert/strict'
import { noteInfo, setNoteInfo, withoutNoteInfo, hasNoteInfo } from '../web/note-info.mjs'
import { setCompleted, isCompleted, composeImages, stripImages } from '../web/media-format.mjs'
import { encodeArchive, decodeArchive } from '../web/backup.mjs'

test('creation, pin and favorite survive Markdown, photos, completion and backup',async()=>{
  const original='# План\n\nТекст', created=1772971200000, image='a'.repeat(64)
  const state={created,pinned:true,favorite:true}
  let value=setNoteInfo(original,state)
  assert.deepEqual(noteInfo(value),state)
  assert.equal(withoutNoteInfo(value),original)
  value=composeImages(value,[image]);value=setCompleted(value,true)
  assert.equal(isCompleted(value),true)
  assert.deepEqual(noteInfo(value),state)
  assert.equal(withoutNoteInfo(stripImages(value)),setCompleted(original,true))
  const id='00000000-0000-4000-8000-000000000001'
  // Use a no-image copy; image integrity is covered by attachment archive tests.
  const plain=setNoteInfo(original,state), bytes=await encodeArchive([{id,text:plain}])
  assert.deepEqual(noteInfo((await decodeArchive(bytes))[0].text),state)
  const modified=setNoteInfo(plain,{...state,pinned:false})
  assert.equal(noteInfo(modified).created,created)
  assert.equal(withoutNoteInfo(modified),original)
})
test('legacy and malformed notes are never rewritten or interpreted as valid metadata',()=>{
  const legacy='# Старое\n\nТекст', bad='<!-- moroshka-note: created=9999999999999999 pinned=1 favorite=1 -->\n\n'+legacy
  assert.deepEqual(noteInfo(legacy),{created:0,pinned:false,favorite:false})
  assert.equal(withoutNoteInfo(bad),bad)
  assert.equal(hasNoteInfo(bad),false)
  assert.equal(withoutNoteInfo(setNoteInfo(bad,{created:0,pinned:true,favorite:false})),bad)
})
