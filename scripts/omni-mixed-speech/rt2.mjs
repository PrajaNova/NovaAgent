// step 1 auto (tool decision); after a tool call, send the result and ask for the reply in text+audio
import fs from 'node:fs';
const [, , inWav, toolOut, outWav] = process.argv;
const pcm = fs.readFileSync(inWav).subarray(44);
const ws = new WebSocket('ws://127.0.0.1:8099/v1/realtime');
const t = () => performance.now(); const send = (o) => ws.send(JSON.stringify(o));
let t0 = 0, step = 1, call = null, firstAudio = null, firstText = null, text = '', audio = [], order = '';
ws.onopen = () => {
  send({ type: 'session.update', session: { type: 'realtime', tools: JSON.parse(fs.readFileSync(new URL('tools.json', import.meta.url), 'utf8')), audio: { input: { format: { type: 'audio/pcm', rate: 16000 }, turn_detection: null } } } });
  for (let i = 0; i < pcm.length; i += 32000) send({ type: 'input_audio_buffer.append', audio: pcm.subarray(i, i + 32000).toString('base64') });
  send({ type: 'input_audio_buffer.commit' }); t0 = t(); send({ type: 'response.create', response: {} });
};
ws.onmessage = (m) => {
  const e = JSON.parse(m.data);
  if (e.type === 'error') console.log('ERROR', JSON.stringify(e));
  if (e.type === 'response.function_call_arguments.done') { call = e; console.log(`step1 ${Math.round(t() - t0)}ms TOOL`, e.name, e.arguments); }
  if (step === 2 && e.type === 'response.output_text.delta') { firstText ??= t() - t0; text += e.delta; if (!order.endsWith('T')) order += 'T'; }
  if (step === 2 && e.type === 'response.output_audio.delta') { firstAudio ??= t() - t0; audio.push(Buffer.from(e.delta, 'base64')); if (!order.endsWith('A')) order += 'A'; }
  if (e.type === 'response.done') {
    if (step === 1 && call) {
      step = 2; t0 = t();
      send({ type: 'conversation.item.create', item: { type: 'function_call_output', call_id: call.call_id, output: toolOut } });
      send({ type: 'response.create', response: { output_modalities: ['text', 'audio'] } });
      return;
    }
    const a = Buffer.concat(audio), h = Buffer.alloc(44), rate = 24000;
    h.write('RIFF', 0); h.writeUInt32LE(36 + a.length, 4); h.write('WAVEfmt ', 8); h.writeUInt32LE(16, 16); h.writeUInt16LE(1, 20); h.writeUInt16LE(1, 22);
    h.writeUInt32LE(rate, 24); h.writeUInt32LE(rate * 2, 28); h.writeUInt16LE(2, 32); h.writeUInt16LE(16, 34); h.write('data', 36); h.writeUInt32LE(a.length, 40);
    if (a.length) fs.writeFileSync(outWav, Buffer.concat([h, a]));
    console.log(JSON.stringify({ step2: true, firstTextMs: firstText && Math.round(firstText), firstAudioMs: firstAudio && Math.round(firstAudio), totalMs: Math.round(t() - t0), audioSec: +(a.length / 2 / rate).toFixed(2), order, text }));
    ws.close(); setTimeout(() => process.exit(0), 50);
  }
};
setTimeout(() => { console.log('TIMEOUT'); process.exit(2); }, 120000);
