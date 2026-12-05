import test from 'node:test';
import assert from 'node:assert/strict';
import { createApp } from './server.js';
import { title } from 'node:process';


async function withServer(fn,env={}){
    const server = createApp(env).listen(0,'127.0.0.1');
    await new Promise((resolve)=> server.once('listening',resolve));
    const base = `http://127.0.0.1:${server.address().port}`;
    const call = async (method, path, body)=>{
        const res = await fetch(base+path,{
            method,
            headers:body===undefined?{}:{'Content-Type':'application/json'},
            body:body===undefined?undefined:JSON.stringify(body),
        });
        const text = await res.text();
        return {status:res.status,body:text?JSON.parse(text):null};
    };

    try{await fn(call);} finally{await new Promise((resolve)=>server.close(resolve));}

}

test('GET /healthz answers ok',() => withServer(async (call)=>{
    assert.deepEqual(await call('GET','/healthz'),{status:200,body:{status:'ok'}});
}));

test('GET /tasks start empty',()=> withServer(async (call)=>{
    assert.deepEqual(await call('GET','/tasks'),{status:200,body:[]});
}));

test('POST /tasks create a task (201) with an id and done=false',()=>withServer(async (call)=>{
    const r = await call('POST','/tasks',{title:' learn kubernetes '});
    assert.equal(r.status,201);
    assert.deepEqual(r.body,{id:1,title:'learn kubernetes',done:false});
}));


test('POST /tasks reject a missing , empty, non-string or too long title (400)',()=>withServer(async (call)=>{
    for (const body of [{},{title:''},{title:' '},{title:42},{title:'x'.repeat(101)}]){
        assert.equal((await call ('POST','/tasks',body)).status,400,JSON.stringify(body).slice(0,40));
    }
    assert.deepEqual((await call('GET','/tasks')).body,[],'a rejected POST must not create anything');
}));

test('GET /tasks lists task in order; GET /tasks/:id returns one; unknow id is 404',()=>withServer(async (call)=>{
    await call('POST','/tasks',{title:'a'});
    await call('POST','/tasks',{title:'b'});
    assert.deepEqual((await call('GET','/tasks')).body.map((t)=>t.title),['a','b']);
    assert.equal((await call('GET','/tasks/2')).body.title,'b');
    assert.equal((await call('GET', '/tasks/99')).status, 404);
    assert.equal((await call('GET', '/tasks/abc')).status, 404);
}));

test('PUT /tasks/:id changes title and done and keeps the id',()=>withServer(async (call)=>{
    await call('POST','/tasks',{title:'write guide'});
    const r = await call('PUT','/tasks/1',{title:'write the guide',done:true});
    assert.deepEqual(r,{status:200,body:{id:1,title:'write the guide',done:true}});
    assert.equal((await call('GET','/tasks/1')).body.done,true,'the change must be stored');
}));

test('PUT /tasks/:id validates: bad title or done is 400 and changes nothing; unknown id is 404',()=>withServer(async (call)=>{
    await call('POST','/tasks',{title:'keep me'});
    assert.equal((await call('PUT','/tasks/1',{title:''})).status,400);
    assert.equal((await call('PUT','/tasks/1',{done:'yes'})).status,400);
    assert.deepEqual((await call('GET','/tasks/1')).body,{id:1,title:'keep me',done:false});
    assert.equal((await call('PUT','/tasks/99',{done:true})).status,404);
}));

test('DELETE /tasks/:id returns 204 removes only that task and a second delete is 404',()=>withServer(async (call)=>{
    for (const title of ['a','b','c']) await call('POST','/tasks',{title});
    assert.equal((await call('DELETE','/tasks/2')).status,204);
    assert.deepEqual((await call('GET','/tasks')).body.map((t)=>t.title),['a','c']);
    assert.equal((await call('DELETE','/tasks/2')).status,404);

}));

test('ids are never reused after a delete',()=>withServer(async (call)=>{
    await call('POST','/tasks',{title:'a'});
    await call('DELETE','/tasks/1');
    assert.equal((await call('POST','/tasks',{title:'b'})).body.id,2);
}));


test('GET /whoami reports the pod name, the task count, and whether API_KEY is set (never its value)', async () => {
  await withServer(async (call) => {
    await call('POST', '/tasks', { title: 'x' });
    const r = await call('GET', '/whoami');
    assert.equal(r.body.app, 'crud-api');
    assert.equal(r.body.tasksInThisPod, 1);
    assert.equal(r.body.apiKeyConfigured, false);
    assert.ok(typeof r.body.pod === 'string' && r.body.pod.length > 0);
  });
  await withServer(async (call) => {
    const r = await call('GET', '/whoami');
    assert.equal(r.body.app, 'from-env');
    assert.equal(r.body.apiKeyConfigured, true);
    assert.ok(!JSON.stringify(r.body).includes('s3cret'), 'the secret value must never be returned');
  }, { APP_NAME: 'from-env', API_KEY: 's3cret' });
});

test('unknown routes and bad JSON answer as JSON', () => withServer(async (call) => {
  assert.deepEqual(await call('GET', '/nope'), { status: 404, body: { error: 'not found' } });
}));

test('malformed JSON is a 400, not a crash', async () => {
  const server = createApp({}).listen(0, '127.0.0.1');
  await new Promise((resolve) => server.once('listening', resolve));
  try {
    const res = await fetch(`http://127.0.0.1:${server.address().port}/tasks`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{oops' });
    assert.equal(res.status, 400);
    assert.ok((await res.json()).error);
  } finally { await new Promise((resolve) => server.close(resolve)); }
});