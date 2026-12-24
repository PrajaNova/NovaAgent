// usage: node rt.mjs <in.wav 16k mono s16> <modes: text,audio> <out.wav> [tools.json]
import fs from 'node:fs';
const [, , inWav, modes, outWav, toolsFile] = process.argv;
const pcm = fs.readFileSync(inWav).subarray(44);
const ws = new WebSocket('ws://127.0.0.1:8099/v1/realtime');
const t = () => performance.now();
let t0 = 0, firstText = null, firstAudio = null, text = '', audio = [], order = [], events = {};
const send = (o) => ws.send(JSON.stringify(o));
ws.onopen = () => {
  const session = { type: 'realtime', audio: { input: { format: { type: 'audio/pcm', rate: 16000 }, turn_detection: null } } };
  if (toolsFile) session.tools = JSON.parse(fs.readFileSync(toolsFile, 'utf8'));
  send({ type: 'session.update', session });
  for (let i = 0; i < pcm.length; i += 32000) send({ type: 'input_audio_buffer.append', audio: pcm.subarray(i, i + 32000).toString('base64') });
  send({ type: 'input_audio_buffer.commit' });
  t0 = t();
  send({ type: 'response.create', response: modes === 'auto' ? {} : { output_modalities: modes.split(',') } });
};
ws.onmessage = (m) => {
  const e = JSON.parse(m.data);
  events[e.type] = (events[e.type] || 0) + 1;
  if (e.type === 'error') { console.log('ERROR', JSON.stringify(e)); }
  if (e.type === 'response.output_text.delta' || e.type === 'response.output_audio_transcript.delta') {
    if (firstText === null) firstText = t() - t0;
    text += e.delta; if (order.at(-1) !== 'T') order.push('T');
  }
  if (e.type === 'response.output_audio.delta') {
    if (firstAudio === null) firstAudio = t() - t0;
    audio.push(Buffer.from(e.delta, 'base64')); if (order.at(-1) !== 'A') order.push('A');
  }
  if (e.type === 'response.function_call_arguments.done') console.log('TOOL CALL', e.name, e.arguments);
  if (e.type === 'response.done') {
    const total = t() - t0;
    const a = Buffer.concat(audio);
    const h = Buffer.alloc(44); const rate = 24000;
    h.write('RIFF', 0); h.writeUInt32LE(36 + a.length, 4); h.write('WAVEfmt ', 8); h.writeUInt32LE(16, 16); h.writeUInt16LE(1, 20); h.writeUInt16LE(1, 22);
    h.writeUInt32LE(rate, 24); h.writeUInt32LE(rate * 2, 28); h.writeUInt16LE(2, 32); h.writeUInt16LE(16, 34); h.write('data', 36); h.writeUInt32LE(a.length, 40);
    if (a.length) fs.writeFileSync(outWav, Buffer.concat([h, a]));
    console.log(JSON.stringify({ modes, firstTextMs: firstText && Math.round(firstText), firstAudioMs: firstAudio && Math.round(firstAudio), totalMs: Math.round(total), audioSec: +(a.length / 2 / rate).toFixed(2), order: order.join(''), text, status: e.response?.status }));
    ws.close(); setTimeout(() => process.exit(0), 50);
  }
};
ws.onerror = (e) => { console.log('WS ERROR', e.message); process.exit(1); };
setTimeout(() => { console.log('TIMEOUT', JSON.stringify(events)); process.exit(2); }, 120000);
