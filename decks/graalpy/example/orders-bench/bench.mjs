// Same load for every orders app: first calls, 500 x /ping and /quote, 50 x /report (1,000 orders), 16 concurrent clients.
// usage: node bench.mjs <port> <label>
const port = process.argv[2], label = process.argv[3];
const base = `http://localhost:${port}`;
const order = JSON.stringify({country: "NL", items: [
  {sku: "A1", qty: 2, price: 19.99}, {sku: "B7", qty: 1, price: 149.0}, {sku: "C3", qty: 5, price: 4.5},
  {sku: "D9", qty: 3, price: 12.25}, {sku: "E2", qty: 1, price: 89.9}]});
const countries = ["DE", "NL", "TR", "US"];
const orders = JSON.stringify(Array.from({length: 1000}, (_, i) => ({
  country: countries[i % 4], date: `2026-${String(1 + (i % 12)).padStart(2, "0")}-15`,
  items: Array.from({length: 1 + (i % 5)}, (_, j) => ({sku: `S${j}`, qty: 1 + (j % 3), price: 10 + j * 7.5}))})));
async function time(path, body) {
  const t = performance.now();
  const r = await fetch(base + path, body ? {method: "POST", body, headers: {"Content-Type": "application/json"}} : {});
  await r.text(); if (!r.ok) throw new Error(path + " " + r.status);
  return performance.now() - t;
}
const pct = (a, p) => { const s = [...a].sort((x, y) => x - y); return s[Math.min(s.length - 1, Math.floor(p * s.length))]; };
const fmt = a => `p50 ${pct(a, .5).toFixed(1)}ms  p95 ${pct(a, .95).toFixed(1)}ms  max ${Math.max(...a).toFixed(1)}ms`;
const firsts = {ping: await time("/ping"), quote: await time("/quote", order), report: await time("/report", orders)};
console.log(`[${label}] first call: ping ${firsts.ping.toFixed(1)}ms, quote ${firsts.quote.toFixed(1)}ms, report ${firsts.report.toFixed(1)}ms`);
for (const [name, path, body, n] of [["ping", "/ping", null, 500], ["quote", "/quote", order, 500], ["report(1000 orders)", "/report", orders, 50]]) {
  const xs = []; for (let i = 0; i < n; i++) xs.push(await time(path, body));
  console.log(`[${label}] ${name.padEnd(20)} n=${n}  ${fmt(xs)}  (first 10 avg ${(xs.slice(0,10).reduce((a,b)=>a+b)/10).toFixed(1)}ms, last 50 avg ${(xs.slice(-50).reduce((a,b)=>a+b)/Math.min(50,xs.length)).toFixed(1)}ms)`);
}
// concurrency: 16 clients x 50 quotes
const t0 = performance.now(); const all = [];
await Promise.all(Array.from({length: 16}, async () => { for (let i = 0; i < 50; i++) all.push(await time("/quote", order)); }));
console.log(`[${label}] quote, 16 concurrent clients: ${(all.length / ((performance.now() - t0) / 1000)).toFixed(0)} req/s  ${fmt(all)}`);
console.log(`[${label}] payload: ${(orders.length/1024).toFixed(0)} KB report body`);
