import express from 'express';
import os from 'node:os';
import { fileURLToPath } from 'node:url';


export function createApp(env=process.env){
    const app = express();
    app.disable('x-powered-by');
    app.use(express.json({limit:'10kb'}));


    app.use((req,res,next)=>{
        res.on('finish',()=>{
            console.log(`${req.method} ${req.originalUrl} -> ${res.statusCode}`)
        });
        next();
    });


    const tasks = [];
    let nextId = 1;
    const startedAt= new Date().toISOString();

    const cleanTitle = (v) =>{
        return (typeof v  === 'string' && v.trim() !== '' && v.trim().length<=100 ? v.trim() : null);
    }


    const find = (req)=>{
        return tasks.find((t)=>{
            if(t.id===Number(req.params.id)){
                return t;
            }
        });
    };


    app.get('/',(_req,res)=>{
        return res.json({app:env.APP_NAME||'crud-api',routes:['/healthz','/whoami','/tasks']});
    });

    app.get('/healthz',(_req,res)=>res.json({status:'ok'}));


    app.get('/whoami',(_req,res)=>{
        return res.json({
            app: env.APP_NAME || 'crud-api',
            pod:os.hostname(),
            startedAt,
            tasksInThisPod:tasks.length,
            apiKeyConfigured:Boolean(env.API_KEY),
        });
    });

    //----CRUD-----
    //Create

    app.post('/tasks',(req,res)=>{
        const title = cleanTitle(req.body && req.body.title);
        if (!title) return res.status(400).json({error:'title is required (1-100 characters)'});
        const task = {id:nextId++,title,done:false};
        tasks.push(task);
        return res.status(201).json(task);
    });

    //Read: all , and one 
    app.get('/tasks',(_req,res)=>res.json(tasks));
    app.get('/tasks/:id',(req,res)=>{
        const task = find(req);
        if(!task) return res.status(404).json({error:'task not found'});
        return res.json(task);
    });

    //Update
    app.put('/tasks/:id',(req,res)=>{
        const task = find(req);
        if (!task) return res.status(404).json({error:'task not found'});
        const body = req.body || {};
        if(body.title !== undefined){
            const title = cleanTitle(body.title);
            if(!title) return res.status(400).json({error:'title must be 1-100 characters'});
            task.title = title;
        };
        if (body.done !== undefined){
            if (typeof body.done !== 'boolean') return res.status(400).json({error:'done must be true or false'});
            task.done = body.done;
        };
        return res.json(task);
    });


    //Delete 
    app.delete('/tasks/:id',(req,res)=>{
        const task = find(req);
        if(!task) return res.status(404).json({error:'not found'});
        tasks.splice(tasks.indexOf(task),1);
        res.status(204).end();
    });

    app.use((_req,res)=>res.status(404).json({error:'not found'}));
    app.use((err,_req,res,_next)=>{
        const status = err.status || 500;
        if (status>=500) console.error(err);
        res.status(status).json({error:status>=500 ? 'internal error':err.message});
    });

    return app;
};

if (process.argv[1]===fileURLToPath(import.meta.url)) {
    const port = Number(process.env.PORT) || 3000;
    const server = createApp().listen(port,'0.0.0.0',()=>console.log(`listerning on: ${port}`));
    process.on('SIGTERM',()=>server.close(()=>process.exit(0)));
};