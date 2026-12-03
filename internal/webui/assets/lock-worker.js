// HTTP-LAN fallback for the local lock. Fixed-size PBKDF2-HMAC-SHA-256
// (RFC 8018 §5.2, FIPS 180-4 §6.2). One 32-byte output block; the precomputed
// ipad/opad states avoid repeated key expansion or allocations in the loop.
'use strict';
function localLockDerive(password, salt, rounds) {
  if (!(password instanceof Uint8Array) || password.length < 1 || password.length > 256 ||
      !(salt instanceof Uint8Array) || salt.length !== 16 || !Number.isInteger(rounds) || rounds < 1 || rounds > 2000000) throw Error('Invalid lock parameters');
  const K = Uint32Array.of(0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2);
  const iv = Uint32Array.of(0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19);
  const w = new Uint32Array(64), rotr = (v,n) => (v >>> n) | (v << (32-n));
  function compress(state, block, out) {
    w.set(block);
    for (let i=16;i<64;i++) {
      const x=w[i-15], y=w[i-2];
      w[i]=w[i-16]+(rotr(x,7)^rotr(x,18)^(x>>>3))+w[i-7]+(rotr(y,17)^rotr(y,19)^(y>>>10));
    }
    let a=state[0]|0,b=state[1]|0,c=state[2]|0,d=state[3]|0,e=state[4]|0,f=state[5]|0,g=state[6]|0,h=state[7]|0;
    for(let i=0;i<64;i++) {
      const t=(h+(rotr(e,6)^rotr(e,11)^rotr(e,25))+((e&f)^(~e&g))+K[i]+w[i])|0;
      const u=((rotr(a,2)^rotr(a,13)^rotr(a,22))+((a&b)^(a&c)^(b&c)))|0;
      h=g;g=f;f=e;e=(d+t)|0;d=c;c=b;b=a;a=(t+u)|0;
    }
    out[0]=state[0]+a;out[1]=state[1]+b;out[2]=state[2]+c;out[3]=state[3]+d;
    out[4]=state[4]+e;out[5]=state[5]+f;out[6]=state[6]+g;out[7]=state[7]+h;
  }
  const words = bytes => { const out=new Uint32Array(bytes.length/4), dv=new DataView(bytes.buffer,bytes.byteOffset,bytes.byteLength); for(let i=0;i<out.length;i++) out[i]=dv.getUint32(4*i); return out; };
  const bytes = ws => { const b=new Uint8Array(ws.length*4), dv=new DataView(b.buffer); ws.forEach((x,i)=>dv.setUint32(4*i,x)); return b; };
  const keyBlock=new Uint8Array(64);
  if(password.length>64) {
    const padded=new Uint8Array(64*Math.ceil((password.length+9)/64));padded.set(password);padded[password.length]=128;
    new DataView(padded.buffer).setUint32(padded.length-4,password.length*8);
    const digest=iv.slice();for(let i=0;i<padded.length;i+=64) compress(digest, words(padded.subarray(i,i+64)), digest);
    keyBlock.set(bytes(digest));padded.fill(0);digest.fill(0);
  } else keyBlock.set(password);
  const key=words(keyBlock), inner=new Uint32Array(8), outer=new Uint32Array(8);
  compress(iv,key.map(x=>x^0x36363636),inner); compress(iv,key.map(x=>x^0x5c5c5c5c),outer);keyBlock.fill(0);key.fill(0);
  const block=new Uint32Array(16), u=new Uint32Array(8);
  // The first PRF input is salt || big-endian 1. Subsequent HMAC inputs
  // and every outer hash contain exactly 32 bytes after the 64-byte pad.
  block.set(words(salt));block[4]=1;block[5]=0x80000000;block[15]=(64+20)*8;compress(inner,block,u);
  block.fill(0);block[8]=0x80000000;block[15]=(64+32)*8;block.set(u);compress(outer,block,u);
  const result=u.slice();for(let i=1;i<rounds;i++) { block.set(u);compress(inner,block,u);block.set(u);compress(outer,block,u);for(let j=0;j<8;j++)result[j]^=u[j]; }
  const output=bytes(result);inner.fill(0);outer.fill(0);w.fill(0);block.fill(0);u.fill(0);result.fill(0);return output;
}
self.onmessage = ({data}) => {
  try { const digest=localLockDerive(data.bytes, data.salt, data.rounds);self.postMessage(digest,[digest.buffer]); }
  catch { self.postMessage(null); }
  finally { if (data?.bytes instanceof Uint8Array) data.bytes.fill(0); }
};
