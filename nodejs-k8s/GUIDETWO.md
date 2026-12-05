# Node.js CRUD (JWT + Mongoose) → Docker → Kompose → Kubernetes (k3s on DigitalOcean): Ingress first, then Gateway API, then Helm

A compact end-to-end guide. Order: **build app → containerize → learn K8s → build cluster → convert with Kompose → deploy behind an Ingress with Let's Encrypt → understand Ingress vs Gateway API → migrate to a Gateway → package everything as a Helm chart → debug.**

The same app and the same Service are exposed three ways, so you can compare them: with an **Ingress** (§7), with a **Gateway API** `Gateway` + `HTTPRoute` (§9), and with a **Helm chart** that can do either (§10). A free **Let's Encrypt** certificate is requested and renewed automatically by cert-manager in all of them. **Secrets are never written to a file or pushed to GitHub**: they are created with `kubectl create secret`.

| Section | What you get |
|---|---|
| §1–§5 | The app, Docker, how Kubernetes works, the cluster |
| **§6 Kompose** | Turn a `docker-compose.yml` into Kubernetes YAML, what it does well and what it gets wrong |
| **§7 Deploy with an Ingress** | Plain YAML + Traefik Ingress + HTTPS |
| **§8 Ingress vs Gateway API** | The differences, side by side |
| **§9 Migrate to Gateway API** | Run both, test on a temporary hostname, cut over, clean up, roll back |
| **§10 Helm** | A chart with `values.yaml`, an `ingress`/`gateway`/`none` switch, upgrade and rollback |
| §11–§12 | `kubectl` essentials and debugging, next steps |

---

## 1. The Node.js CRUD app (Express + JWT + Mongoose)

```
app/
├── Dockerfile
├── .dockerignore
├── package.json
└── src/
    ├── index.js
    ├── middleware/auth.js
    ├── models/User.js
    ├── models/Item.js
    └── routes/{auth.js,items.js}
```

```bash
mkdir -p app/src/{middleware,models,routes} && cd app
npm init -y
npm i express mongoose jsonwebtoken bcryptjs dotenv
```

In `package.json` add: `"scripts": { "start": "node src/index.js" }`

**src/index.js**
```js
require('dotenv').config();
const express = require('express');
const mongoose = require('mongoose');

const app = express();
app.use(express.json());

app.get('/health', (_, res) => res.json({ status: 'ok' })); // used by K8s probes
app.use('/auth', require('./routes/auth'));
app.use('/items', require('./routes/items'));

const PORT = process.env.PORT || 3000;
mongoose
  .connect(process.env.MONGO_URI)
  .then(() => app.listen(PORT, () => console.log(`Listening on ${PORT}`)))
  .catch((e) => { console.error('Mongo connection failed', e); process.exit(1); });
```

**src/models/User.js**
```js
const { Schema, model } = require('mongoose');
module.exports = model('User', new Schema({
  email: { type: String, required: true, unique: true },
  password: { type: String, required: true },
}));
```

**src/models/Item.js**
```js
const { Schema, model } = require('mongoose');
module.exports = model('Item', new Schema({
  title: { type: String, required: true },
  description: String,
  owner: { type: Schema.Types.ObjectId, ref: 'User', required: true },
}, { timestamps: true }));
```

**src/middleware/auth.js**
```js
const jwt = require('jsonwebtoken');
module.exports = (req, res, next) => {
  const token = (req.headers.authorization || '').replace('Bearer ', '');
  try {
    req.user = jwt.verify(token, process.env.JWT_SECRET);
    next();
  } catch {
    res.status(401).json({ error: 'Invalid or missing token' });
  }
};
```

**src/routes/auth.js**
```js
const router = require('express').Router();
const bcrypt = require('bcryptjs');
const jwt = require('jsonwebtoken');
const User = require('../models/User');

router.post('/register', async (req, res) => {
  try {
    const { email, password } = req.body;
    const user = await User.create({ email, password: await bcrypt.hash(password, 10) });
    res.status(201).json({ id: user._id, email: user.email });
  } catch (e) { res.status(400).json({ error: e.message }); }
});

router.post('/login', async (req, res) => {
  const { email, password } = req.body;
  const user = await User.findOne({ email });
  if (!user || !(await bcrypt.compare(password, user.password)))
    return res.status(401).json({ error: 'Bad credentials' });
  const token = jwt.sign({ id: user._id }, process.env.JWT_SECRET, { expiresIn: '1h' });
  res.json({ token });
});

module.exports = router;
```

**src/routes/items.js**
```js
const router = require('express').Router();
const auth = require('../middleware/auth');
const Item = require('../models/Item');

router.use(auth);

router.post('/', async (req, res) => {
  const item = await Item.create({ ...req.body, owner: req.user.id });
  res.status(201).json(item);
});
router.get('/', async (req, res) => res.json(await Item.find({ owner: req.user.id })));
router.get('/:id', async (req, res) => {
  const item = await Item.findOne({ _id: req.params.id, owner: req.user.id });
  item ? res.json(item) : res.status(404).json({ error: 'Not found' });
});
router.put('/:id', async (req, res) => {
  const item = await Item.findOneAndUpdate(
    { _id: req.params.id, owner: req.user.id }, req.body, { new: true });
  item ? res.json(item) : res.status(404).json({ error: 'Not found' });
});
router.delete('/:id', async (req, res) => {
  const item = await Item.findOneAndDelete({ _id: req.params.id, owner: req.user.id });
  item ? res.status(204).end() : res.status(404).json({ error: 'Not found' });
});

module.exports = router;
```

**Test (after Docker section, via compose):**
```bash
curl -X POST localhost:3000/auth/register -H 'Content-Type: application/json' -d '{"email":"a@b.com","password":"secret"}'
TOKEN=$(curl -s -X POST localhost:3000/auth/login -H 'Content-Type: application/json' -d '{"email":"a@b.com","password":"secret"}' | jq -r .token)
curl -X POST localhost:3000/items -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"title":"first"}'
curl localhost:3000/items -H "Authorization: Bearer $TOKEN"
```

---

## 2. Docker

### Core concepts

| Concept | What it is |
|---|---|
| **Image** | Read-only, layered template (your app + runtime + deps). Built from a Dockerfile. |
| **Container** | A running instance of an image (an isolated process using Linux namespaces + cgroups). |
| **Volume** | Docker-managed persistent storage that outlives containers. |
| **Network** | Virtual network so containers can talk to each other (by name on user-defined networks). |
| **Registry** | Where images are stored/pulled (Docker Hub, GHCR, etc.). |

### Dockerfile

**Dockerfile**
```dockerfile
FROM node:20-alpine
WORKDIR /usr/src/app
COPY package*.json ./
RUN npm ci --omit=dev          # layer cached unless package files change
COPY src ./src
ENV NODE_ENV=production
EXPOSE 3000
USER node                      # don't run as root
CMD ["npm", "start"]
```

**.dockerignore**
```
node_modules
.env
.git
```

### Images

```bash
docker build -t youruser/crud-app:1.0 .
docker images                       # list
docker image rm <id>                # delete
docker login && docker push youruser/crud-app:1.0
docker history youruser/crud-app:1.0   # see layers
```

> Building on an Apple Silicon Mac for x86 droplets? Use `docker build --platform linux/amd64 ...`

### Containers

```bash
docker run -d --name api -p 3000:3000 youruser/crud-app:1.0   # -p host:container
docker ps            # running   (docker ps -a = all)
docker logs -f api
docker exec -it api sh
docker stop api && docker rm api
```

### Volumes

```bash
docker volume create mongo-data
docker run -d --name mongo -v mongo-data:/data/db mongo:7
docker volume ls
docker volume inspect mongo-data
```
Bind mount (host folder → container): `-v $(pwd)/data:/data/db`

### Networks

```bash
docker network create appnet
docker run -d --name mongo --network appnet -v mongo-data:/data/db mongo:7
docker run -d --name api --network appnet -p 3000:3000 \
  -e MONGO_URI=mongodb://mongo:27017/crudapp -e JWT_SECRET=devsecret youruser/crud-app:1.0
docker network ls
docker network inspect appnet
```
Drivers: `bridge` (default, single host), `host` (shares host network), `none`, `overlay` (multi-host/Swarm).
On a **user-defined** bridge, containers resolve each other by **name** (`mongo`).

### docker-compose (run everything locally)

**docker-compose.yml**
```yaml
services:
  mongo:
    image: mongo:7
    volumes: [mongo-data:/data/db]
  api:
    build: .
    ports: ["3000:3000"]
    environment:
      MONGO_URI: mongodb://mongo:27017/crudapp
      JWT_SECRET: devsecret        # local dev ONLY. In the cluster the secret is created with kubectl (§7.1)
    depends_on: [mongo]
volumes:
  mongo-data:
```
```bash
docker compose up -d --build
docker compose logs -f api
docker compose down          # add -v to also delete volumes
```

Push the image so the cluster can pull it:
```bash
docker push youruser/crud-app:1.0
```

---

## 3. Kubernetes fundamentals

Docker runs containers on **one** machine. Kubernetes (K8s) runs them across **many** machines and keeps them healthy: scheduling, self-healing, scaling, rolling updates, service discovery.

You describe **desired state** in YAML; K8s controllers continuously reconcile **actual state** to match it.

### Internal architecture

```
                 ┌────────────── CONTROL PLANE (master) ──────────────┐
 kubectl ──────► │ kube-apiserver  ◄──►  etcd (cluster state DB)      │
                 │ kube-scheduler (picks node for new pods)           │
                 │ controller-manager (reconcile loops: RS, node...)  │
                 └───────────────────────┬────────────────────────────┘
                                         │
              ┌──────────────────────────┴───────────────────────┐
        ┌─────▼──────── WORKER NODE ───────┐      ┌─────── WORKER NODE ───────┐
        │ kubelet (runs/monitors pods)     │ ...  │ kubelet                   │
        │ kube-proxy (service networking)  │      │ kube-proxy                │
        │ container runtime (containerd)   │      │ containerd                │
        │  [Pod] [Pod] [Pod]               │      │  [Pod] [Pod]              │
        └──────────────────────────────────┘      └───────────────────────────┘
```

| Component | Role |
|---|---|
| **kube-apiserver** | Front door. Every command/component talks to it (REST). |
| **etcd** | Key-value store holding all cluster state. |
| **scheduler** | Assigns unscheduled pods to nodes (resources, affinity, taints). |
| **controller-manager** | Runs controllers (ReplicaSet, Node, Deployment…) that reconcile state. |
| **kubelet** | Node agent; starts containers via the runtime and reports status. |
| **kube-proxy** | Programs iptables/IPVS so Services route to pods. |
| **container runtime** | containerd/CRI-O; actually runs containers. |

**k3s** is a lightweight, single-binary K8s distro (great for small VPSes). It bundles: SQLite/etcd, containerd, Traefik ingress, CoreDNS, metrics-server, local-path storage provisioner, and ServiceLB. "Server" = master, "agent" = worker.

---

## 4. Build the cluster: 2 DigitalOcean droplets + k3s

### 4.1 Create the droplets
1. Sign up at digitalocean.com → **Create → Droplets**.
2. Image: **Ubuntu 24.04**. Size: **2 GB RAM / 1 vCPU** minimum (master), 2 GB for worker.
3. **Same region and same VPC** for both (they get private IPs, e.g. `10.x.x.x`).
4. Auth: add your **SSH key**. Name them `k3s-master` and `k3s-worker`.
5. Note: master public IP (`MASTER_PUB`), master private IP (`MASTER_PRIV`).

### 4.2 Firewall (Networking → Firewalls)
Apply to both droplets.

| Port | Proto | Source | Why |
|---|---|---|---|
| 22 | TCP | your IP | SSH |
| 6443 | TCP | your IP + worker | K8s API |
| 8472 | UDP | the two droplets | Flannel VXLAN (pod network) |
| 10250 | TCP | the two droplets | kubelet |
| 80 | TCP | anywhere | HTTP, and the Let's Encrypt validation request (**must be open**) |
| 443 | TCP | anywhere | HTTPS |

### 4.3 Install the master (server)
```bash
ssh root@MASTER_PUB
curl -sfL https://get.k3s.io | sh -s - \
  --tls-san MASTER_PUB \
  --node-ip MASTER_PRIV \
  --advertise-address MASTER_PRIV \
  --flannel-iface eth1          # eth1 = VPC interface on DO (check with `ip a`)
sudo k3s kubectl get nodes      # should show Ready
sudo cat /var/lib/rancher/k3s/server/node-token   # copy this token
```

### 4.4 Install the worker (agent)
```bash
ssh root@WORKER_PUB
curl -sfL https://get.k3s.io | \
  K3S_URL=https://MASTER_PRIV:6443 \
  K3S_TOKEN=<token-from-master> \
  sh -s - --node-ip WORKER_PRIV --flannel-iface eth1
```
Back on the master: `sudo k3s kubectl get nodes -o wide` → two nodes `Ready`.

### 4.5 Get the kubeconfig onto your laptop
```bash
scp root@MASTER_PUB:/etc/rancher/k3s/k3s.yaml ~/k3s.yaml
sed -i 's/127.0.0.1/MASTER_PUB/' ~/k3s.yaml        # macOS: sed -i '' ...
export KUBECONFIG=~/k3s.yaml
kubectl get nodes
```
(Install kubectl first: https://kubernetes.io/docs/tasks/tools/). To keep it permanent, merge into `~/.kube/config` or add the `export` to your shell profile.

### 4.6 SSH into a node and see what's running

`kubectl` shows what Kubernetes *believes* is running. SSH shows what the node is *actually* doing. Try `kubectl` first. SSH in when a node itself looks wrong: `NotReady`, a pod stuck in `ContainerCreating`, a full disk, or k3s errors.

**1. Find which node the pod is on, then connect to that node**
```bash
kubectl get pods -n crud -o wide        # the NODE column says k3s-master or k3s-worker
ssh root@MASTER_PUB                     # or WORKER_PUB
ssh -i ~/.ssh/my_key root@WORKER_PUB    # if your key isn't the default one
```
| Part | Meaning |
|---|---|
| `root@IP` | Log in as user `root` at the droplet's **public** IP (the SSH key you added when creating the droplet) |
| `-i ~/.ssh/my_key` | Which private key to use |
| port 22 | Must be open in the DigitalOcean firewall for **your IP** (§4.2). If your home IP changes, update the rule |

**2. On the master: `kubectl` works locally**
```bash
sudo k3s kubectl get nodes -o wide
sudo k3s kubectl get pods -A -o wide     # every pod, every namespace, with node + IP
sudo k3s kubectl get pods -n crud
```
`k3s kubectl` is the `kubectl` bundled in k3s. On the master it finds the admin kubeconfig (`/etc/rancher/k3s/k3s.yaml`) by itself.

> The **worker** only runs the k3s *agent*. It has no admin kubeconfig, so `k3s kubectl` there usually fails with "connection refused". Use `crictl` (next step) or run `kubectl` from your laptop.

**3. On any node: see the containers running on that node**

k3s uses **containerd**, not Docker, so `docker ps` shows nothing. Use `crictl`, which talks to containerd directly:
```bash
sudo k3s crictl pods                                   # pod sandboxes on THIS node
sudo k3s crictl ps                                     # running containers (add -a to include exited ones)
sudo k3s crictl ps --label io.kubernetes.pod.namespace=crud   # only containers of the crud namespace
sudo k3s crictl ps --name api                          # filter by container name
sudo k3s crictl logs <container-id>                    # logs (get the ID from `crictl ps`)
sudo k3s crictl logs --tail 50 -f <container-id>       # last 50 lines, then follow
sudo k3s crictl exec -it <container-id> sh             # shell inside the container
sudo k3s crictl stats                                  # CPU / memory per container
sudo k3s crictl images                                 # images already pulled on this node
```
`crictl ps` lists container ID, image, state, name and the pod it belongs to. You only need the first few characters of an ID.

> Look, don't fix, from here. If you `crictl stop` or `rm` a container, the kubelet just recreates it. To restart something properly use `kubectl delete pod <pod> -n crud` from your laptop.

**4. Is the node itself healthy?**
```bash
sudo systemctl status k3s              # master  (the worker's service is called k3s-agent)
sudo systemctl status k3s-agent        # worker
sudo journalctl -u k3s -n 100 --no-pager     # master: last 100 log lines
sudo journalctl -u k3s-agent -f              # worker: follow the log live (Ctrl+C to stop)
uptime && free -h && df -h             # load, memory, disk (a full disk breaks pulls and pods)
ss -tlnp | grep -E '6443|10250'        # 6443 = API (master), 10250 = kubelet
sudo ls /var/log/pods                  # raw pod log files kept by the kubelet
```
| Command | What it tells you |
|---|---|
| `systemctl status k3s` / `k3s-agent` | Is the k3s service running, or crash-looping? |
| `journalctl -u … -f` | The reason: joins failing, wrong token, image pull errors, network problems |
| `free -h` / `df -h` | Out of memory or disk, a classic cause of evicted or stuck pods |
| `ss -tlnp` | Which ports are listening, and which process owns them |

**No SSH? Use a debug pod on the node** (run from your laptop):
```bash
kubectl debug node/k3s-worker -it --image=busybox     # node name from `kubectl get nodes`
# inside: the node's filesystem is mounted at /host   →   chroot /host
kubectl get pods                                      # a pod named node-debugger-… was created
kubectl delete pod node-debugger-<suffix>             # clean it up when you're done
```

---

## 5. Kubernetes objects (what you'll deploy)

| Object | Purpose |
|---|---|
| **Pod** | Smallest unit; one or more containers sharing network/storage. Ephemeral — gets a new IP when recreated. |
| **ReplicaSet (RS)** | Ensures N identical pods are running. Rarely created directly. |
| **Deployment** | Manages ReplicaSets; adds **rolling updates and rollbacks**. Use for stateless apps. |
| **Service** | Stable virtual IP + DNS name in front of pods (selected by labels). Types: `ClusterIP` (internal, default), `NodePort` (a port on every node), `LoadBalancer`, headless (`clusterIP: None`, per-pod DNS). |
| **StatefulSet** | Like Deployment but for stateful apps: stable names (`mongo-0`), ordered start/stop, **its own PVC per pod**. |
| **HPA** | HorizontalPodAutoscaler: scales replicas by CPU/memory (needs metrics-server + resource requests). |
| **ConfigMap / Secret** | Config / sensitive config injected as env vars or files. |
| **PVC / PV / StorageClass** | Request & provision persistent storage (k3s default: `local-path`). |
| **Namespace** | Logical partition of cluster resources. |
| **IngressClass / Ingress** | The older way to expose HTTP(S) Services: one object with hosts, paths and TLS, handled by an ingress controller (Traefik in k3s). Used in §7. |
| **GatewayClass** | Says *which controller* handles Gateways. In k3s that is Traefik (`traefik.io/gateway-controller`). |
| **Gateway** | The public entrance: which ports and hostnames to listen on, and which TLS certificate to use. |
| **HTTPRoute** | Routing rules attached to a Gateway: "host `crud.example.com`, path `/` → Service `crud-app`". |
| **ClusterIssuer / Certificate** (cert-manager) | "Get certificates from Let's Encrypt" and the certificate itself, stored in a TLS Secret and renewed automatically. |

Relationship: `Deployment → ReplicaSet → Pods`, `Service → (label selector) → Pods`, `Ingress → Service`, or `HTTPRoute → Gateway` and `HTTPRoute → Service`.

**Ingress vs Gateway API.** Both send outside traffic to Services. §8 compares them, §9 migrates from one to the other.

---

## 6. Kompose: from docker-compose to Kubernetes YAML

### 6.1 What it is

**Kompose** (`kubernetes/kompose`) reads a `docker-compose.yml` and **writes Kubernetes manifests** from it. It is a one-time *generator*, not something that runs in your cluster: you run it, read what it wrote, fix it and apply it with `kubectl`. It is useful when you already have a working Compose file (like the one in §2) and want a first draft of the Kubernetes objects. It is **not** a way to get a production-ready deployment: the generated YAML is a starting point (§6.5).

### 6.2 Install

```bash
# Linux (version used in this guide: 1.37.0)
curl -L https://github.com/kubernetes/kompose/releases/download/v1.37.0/kompose-linux-amd64 -o kompose
chmod +x kompose && sudo mv kompose /usr/local/bin/
# macOS:   brew install kompose
kompose version
```

### 6.3 How it works

Kompose parses the Compose file, then **maps each Compose concept to a Kubernetes object**:

| In `docker-compose.yml` | Becomes | Notes (all seen in the real runs below) |
|---|---|---|
| a **service** | a **Deployment** (default) | `--controller statefulset` or `daemonset` picks another kind. The object is named after the service |
| `image:` | the container `image` | With **only** `build: .` the image becomes just the service name (e.g. `api`), which no cluster can pull. **Always set `image:`** and push it |
| `ports:` | a **Service** (+ `containerPort`) | `3000:3000` gives a Service with port 3000. It is `ClusterIP` unless you set the label `kompose.service.type` |
| `expose:` | a **Service**, no host port | The way to get a Service for a container that publishes nothing (like Mongo) |
| a service with **neither** | **no Service at all** | Kompose only warns: `Service "mongo" won't be created because 'ports' is not specified` |
| `environment:` | `env:` entries | **As plain text** in the Deployment |
| `env_file:` | a **ConfigMap** (`env-configmap.yaml`) | **Every value, secrets included, lands in a ConfigMap**, which is not secret at all |
| a named **volume** | a **PersistentVolumeClaim** | Default size **100Mi**. Set it with the label `kompose.volume.size: 2Gi` on the volume |
| a **bind mount** (`./seed:/seed`) | *ignored* with a warning | `Volume mount on the host … isn't supported` |
| `healthcheck:` | a `livenessProbe` | |
| `deploy.replicas`, `deploy.resources` | `replicas`, `resources.limits` | Memory is written in bytes (`"268435456"`), which is valid |
| `restart:` | `restartPolicy` | Only `always`/`on-failure`/`no`. `unless-stopped` becomes `always` with a warning |
| **`depends_on:`** | **dropped** | Kubernetes has no start order. Use readiness probes and retries (our app exits and is restarted until Mongo is up) |
| a label `kompose.service.expose: "host"` | an **Ingress** | See below |

Labels starting with `kompose.` are the way to give Kompose hints from inside the Compose file.

### 6.4 Run it on our Compose file

**Attempt 1: the Compose file from §2, with the image name added.**

**`kompose/naive/docker-compose.yml`**

```yaml
services:
  mongo:
    image: mongo:7
    volumes: [mongo-data:/data/db]
  api:
    build: .
    image: youruser/crud-app:1.0
    ports: ["3000:3000"]
    environment:
      MONGO_URI: mongodb://mongo:27017/crudapp
      JWT_SECRET: devsecret
    depends_on: [mongo]
volumes:
  mongo-data:
```

```bash
kompose convert -o out      # -o out writes into the existing folder "out"
```

```text
WARN Service "mongo" won't be created because 'ports' is not specified
WARN File don't exist or failed to check if the directory is empty: stat :/data/db: no such file or directory
INFO Kubernetes file "out/api-service.yaml" created
INFO Kubernetes file "out/api-deployment.yaml" created
INFO Kubernetes file "out/mongo-deployment.yaml" created
INFO Kubernetes file "out/mongo-data-persistentvolumeclaim.yaml" created
```

**What it generated** (the `kompose.cmd` and `kompose.version` annotations are left out here to save space; the files in the zip are complete):

**`kompose/naive/out/api-deployment.yaml`**

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  labels:
    io.kompose.service: api
  name: api
spec:
  replicas: 1
  selector:
    matchLabels:
      io.kompose.service: api
  template:
    metadata:
      labels:
        io.kompose.service: api
    spec:
      containers:
        - env:
            - name: JWT_SECRET
              value: devsecret
            - name: MONGO_URI
              value: mongodb://mongo:27017/crudapp
          image: youruser/crud-app:1.0
          name: api
          ports:
            - containerPort: 3000
              protocol: TCP
      restartPolicy: Always
```

**`kompose/naive/out/mongo-deployment.yaml`**

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  labels:
    io.kompose.service: mongo
  name: mongo
spec:
  replicas: 1
  selector:
    matchLabels:
      io.kompose.service: mongo
  strategy:
    type: Recreate
  template:
    metadata:
      labels:
        io.kompose.service: mongo
    spec:
      containers:
        - image: mongo:7
          name: mongo
          volumeMounts:
            - mountPath: /data/db
              name: mongo-data
      restartPolicy: Always
      volumes:
        - name: mongo-data
          persistentVolumeClaim:
            claimName: mongo-data
```

**`kompose/naive/out/mongo-data-persistentvolumeclaim.yaml`**

```yaml
apiVersion: v1
kind: PersistentVolumeClaim
metadata:
  labels:
    io.kompose.service: mongo-data
  name: mongo-data
spec:
  accessModes:
    - ReadWriteOnce
  resources:
    requests:
      storage: 100Mi
```

(`api-service.yaml` is a ClusterIP Service on port 3000.) Compare with §7. **Problems you would hit if you applied this as is:**

| Problem | Why it matters |
|---|---|
| **No `mongo` Service** | The app connects to `mongodb://mongo:27017`. Without a Service there is no DNS name `mongo`, so the app can't reach the database |
| `JWT_SECRET: devsecret` is **in the Deployment** | A secret in YAML (and in Git). We want `secretRef` (§7.1) |
| No **namespace** | Everything lands in `default` |
| Mongo is a **Deployment** with a PVC | Works for one replica; a StatefulSet is the right kind (§7.2) |
| PVC is **100Mi** | Mongo's own files can fill that |
| No probes, no resource requests/limits | See §7.3 |
| Service port `3000`, labels `io.kompose.service` | Works, but differs from our naming |

**Attempt 2: a Compose file written with Kompose in mind**: `expose:` for Mongo, an Ingress hint label, a size label.

**`kompose/improved/docker-compose.yml`**

```yaml
services:
  mongo:
    image: mongo:7
    expose: ["27017"]
    volumes: [mongo-data:/data/db]
  api:
    image: youruser/crud-app:1.0
    ports: ["3000:3000"]
    environment:
      MONGO_URI: mongodb://mongo:27017/crudapp
    labels:
      kompose.service.expose: "crud.example.com"
      kompose.service.type: clusterip
      kompose.image-pull-policy: IfNotPresent
    depends_on: [mongo]
volumes:
  mongo-data:
```

```bash
kompose convert -o out
```

It now also writes `mongo-service.yaml` (ClusterIP on 27017) and this Ingress:

**`kompose/improved/out/api-ingress.yaml`**

```yaml
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  annotations:
    kompose.image-pull-policy: IfNotPresent
    kompose.service.expose: crud.example.com
    kompose.service.type: clusterip
  labels:
    io.kompose.service: api
  name: api
spec:
  rules:
    - host: crud.example.com
      http:
        paths:
          - backend:
              service:
                name: api
                port:
                  number: 3000
            path: /
            pathType: Prefix
```

Two more useful options:

```bash
kompose convert --controller statefulset -o out    # StatefulSet + volumeClaimTemplates instead of Deployment + PVC
kompose convert -c -o chart                         # a Helm chart skeleton (see §10.8)
```

### 6.5 When to use it

| Use Kompose to… | Don't rely on it for… |
|---|---|
| Get a **first draft** quickly from an existing Compose file | **Secrets** (they end up in env or a ConfigMap) |
| **Learn** which Kubernetes object matches which Compose line | Start order, health, resource sizing, security settings |
| Convert a **many-service** file once, then maintain the YAML by hand | Anything you'll keep re-converting: your hand edits are overwritten each time. For repeatable packaging use **Helm** (§10) |

That is why this guide's hand-written YAML in §7 differs from Kompose's output: a namespace, a headless Service and a StatefulSet for Mongo, a Secret created by `kubectl`, probes, resources, an HPA, and an Ingress or Gateway in front.

---

## 7. Deploy the app with plain YAML and an Ingress

Create a folder `k8s/` for the YAML files. **Secrets are the exception: they are never written to a file.** You create them with `kubectl` straight in the cluster, so nothing sensitive ever sits in the repo or gets pushed to GitHub.

### 7.1 Namespace (YAML) + Secret (command line)

**k8s/00-namespace.yaml**
```yaml
apiVersion: v1
kind: Namespace
metadata:
  name: crud
```
```bash
kubectl apply -f k8s/00-namespace.yaml
```

Now create the Secret. The namespace must exist first.

```bash
kubectl -n crud create secret generic app-secret \
  --from-literal=JWT_SECRET="$(openssl rand -base64 48)" \
  --from-literal=MONGO_URI="mongodb://mongo-0.mongo.crud.svc.cluster.local:27017/crudapp"
```

| Part | Meaning |
|---|---|
| `-n crud` | Create it in the `crud` namespace (same one as the Deployment) |
| `create secret generic app-secret` | A Secret of type `Opaque`, named `app-secret` (the name the Deployment's `secretRef` uses) |
| `--from-literal=KEY=VALUE` | One key/value pair; each key becomes an environment variable in the pod |
| `$(openssl rand -base64 48)` | The shell runs this first and pastes in a fresh random string. You never type or see the secret, and it is not in the repo |

The Deployment in §7.3 is unchanged. It still uses `envFrom: secretRef: app-secret`, which turns every key in the Secret into an env var.

**Check it** (values are hidden unless you ask for them):
```bash
kubectl -n crud get secret app-secret                  # exists? shows type and key count
kubectl -n crud describe secret app-secret             # key names + sizes, NOT the values
kubectl -n crud get secret app-secret -o jsonpath='{.data.MONGO_URI}' | base64 -d; echo
```
The last line prints one value: `-o jsonpath=...` picks the field, `base64 -d` decodes it.

> **Base64 is encoding, not encryption.** Anyone who can run `get secret` in this namespace can read every value. Protect your kubeconfig like a password.

**Want to choose the value yourself?** Use a silent prompt so it never appears on screen or in your shell history:
```bash
read -rs JWT_SECRET        # type or paste, nothing is echoed
kubectl -n crud create secret generic app-secret \
  --from-literal=JWT_SECRET="$JWT_SECRET" \
  --from-literal=MONGO_URI="mongodb://mongo-0.mongo.crud.svc.cluster.local:27017/crudapp"
unset JWT_SECRET
```

**Change (rotate) it later.** `create` fails if the Secret already exists, so generate the YAML on the fly and pipe it straight to `apply` (nothing is saved to disk):
```bash
kubectl -n crud create secret generic app-secret \
  --from-literal=JWT_SECRET="$(openssl rand -base64 48)" \
  --from-literal=MONGO_URI="mongodb://mongo-0.mongo.crud.svc.cluster.local:27017/crudapp" \
  --dry-run=client -o yaml | kubectl apply -f -
kubectl -n crud rollout restart deployment/crud-app      # env vars are read only when a pod starts
```
`--dry-run=client -o yaml` means "build the object and print it as YAML, don't send it". `kubectl apply` then updates the real Secret. You may see a harmless warning about a missing `last-applied-configuration` annotation, because the Secret was first made with `create`. Rotating `JWT_SECRET` invalidates every issued token, so all users have to log in again.

Delete it: `kubectl -n crud delete secret app-secret`.

> **Keep it out of Git:** add `*secret*.yaml` to `.gitignore` in case someone later saves one by habit. If you ever want secrets *in* Git, encrypt them first (Sealed Secrets or SOPS, see §12).

### 7.2 MongoDB as a StatefulSet (+ headless Service)
**10-mongo.yaml**
```yaml
apiVersion: v1
kind: Service
metadata:
  name: mongo
  namespace: crud
spec:
  clusterIP: None            # headless → gives pods DNS: mongo-0.mongo
  selector:
    app: mongo
  ports:
    - port: 27017
---
apiVersion: apps/v1
kind: StatefulSet
metadata:
  name: mongo
  namespace: crud
spec:
  serviceName: mongo
  replicas: 1
  selector:
    matchLabels:
      app: mongo
  template:
    metadata:
      labels:
        app: mongo
    spec:
      containers:
        - name: mongo
          image: mongo:7
          ports:
            - containerPort: 27017
          volumeMounts:
            - name: data
              mountPath: /data/db
          resources:
            requests: { cpu: 100m, memory: 256Mi }
  volumeClaimTemplates:        # one PVC per pod, survives pod restarts
    - metadata:
        name: data
      spec:
        accessModes: ["ReadWriteOnce"]
        storageClassName: local-path
        resources:
          requests:
            storage: 2Gi
```

### 7.3 App Deployment + Service (ClusterIP)
**20-app.yaml**
```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: crud-app
  namespace: crud
spec:
  replicas: 2
  selector:
    matchLabels:
      app: crud-app
  template:
    metadata:
      labels:
        app: crud-app
    spec:
      containers:
        - name: api
          image: youruser/crud-app:1.0     # <-- your pushed image
          ports:
            - containerPort: 3000
          envFrom:
            - secretRef:
                name: app-secret
          resources:
            requests: { cpu: 100m, memory: 128Mi }
            limits:   { cpu: 500m, memory: 256Mi }
          readinessProbe:                  # traffic only when ready
            httpGet: { path: /health, port: 3000 }
            initialDelaySeconds: 5
          livenessProbe:                   # restart if it hangs
            httpGet: { path: /health, port: 3000 }
            initialDelaySeconds: 15
---
apiVersion: v1
kind: Service
metadata:
  name: crud-app
  namespace: crud
spec:                          # no `type:` → ClusterIP: reachable only inside the cluster.
  selector:                    # The Ingress (§7.5) is the only public entrance.
    app: crud-app
  ports:
    - port: 80
      targetPort: 3000
```

> Private Docker Hub repo? Create a pull secret the same way, from the command line (never a YAML file):
> `kubectl create secret docker-registry regcred -n crud --docker-username=... --docker-password=... ` and add `imagePullSecrets: [{name: regcred}]` to the pod spec.

### 7.4 HPA
**30-hpa.yaml**
```yaml
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  name: crud-app
  namespace: crud
spec:
  scaleTargetRef:
    apiVersion: apps/v1
    kind: Deployment
    name: crud-app
  minReplicas: 2
  maxReplicas: 6
  metrics:
    - type: Resource
      resource:
        name: cpu
        target:
          type: Utilization
          averageUtilization: 60
```

### 7.5 The entrance: an Ingress (Traefik)

k3s already runs **Traefik** as its Ingress controller and registers an `IngressClass` called `traefik`. Its Service is `type: LoadBalancer`, and k3s's built-in **ServiceLB** makes ports 80/443 listen on every node's public IP, so **no cloud load balancer is needed**.

**Step 0: a DNS record.** Create an **A record** `crud.YOUR_DOMAIN` → `MASTER_PUB` at your DNS provider (Let's Encrypt can only issue a certificate for a name that points at your server). Check it: `dig +short crud.YOUR_DOMAIN`.

**Step 1: check the class exists.**

```bash
kubectl get ingressclass          # traefik   traefik.io/ingress-controller
```

**Step 2: the Ingress.**

**`k8s/ingress/50-ingress.yaml`**

```yaml
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: crud-app
  namespace: crud
  annotations:
    cert-manager.io/cluster-issuer: letsencrypt-staging   # cert-manager sees this and requests the certificate
spec:
  ingressClassName: traefik          # k3s ships Traefik with this class
  tls:
    - hosts: [crud.YOUR_DOMAIN]
      secretName: crud-tls           # Secret that cert-manager creates and renews
  rules:
    - host: crud.YOUR_DOMAIN
      http:
        paths:
          - path: /
            pathType: Prefix
            backend:
              service:
                name: crud-app
                port:
                  number: 80
```

| Field | Meaning |
|---|---|
| `ingressClassName: traefik` | Handled by Traefik |
| `annotations: cert-manager.io/cluster-issuer` | Tells cert-manager (§7.6) to get a certificate for this Ingress, using that issuer |
| `tls[].hosts` + `secretName` | The hostname on the certificate and the Secret where it is stored (cert-manager creates and renews it). Until it exists Traefik serves its built-in default certificate |
| `rules[].host` | Only requests for this hostname match |
| `paths[].path: /` with `Prefix` | Everything under `/` |
| `backend.service` | The Service from §7.3 and its port (**80**, not the container's 3000) |

```bash
sed -i 's#YOUR_DOMAIN#<example.com>#' k8s/ingress/50-ingress.yaml        # macOS: sed -i '' ...
```

### 7.6 HTTPS with Let's Encrypt (cert-manager)

cert-manager asks Let's Encrypt for a certificate, proves you own the domain, stores it in the `crud-tls` Secret, and renews it before it expires. The proof is **HTTP-01**: Let's Encrypt requests `http://crud.YOUR_DOMAIN/.well-known/acme-challenge/<token>`, and cert-manager answers it through a **temporary Ingress** (and a tiny pod) that it creates. That is why **port 80 must be open** in the firewall (§4.2).

**1. Install cert-manager** (uses Helm: [install it](https://helm.sh/docs/intro/install/) first if needed; §10 explains Helm properly):

```bash
helm repo add jetstack https://charts.jetstack.io && helm repo update
helm install cert-manager jetstack/cert-manager \
  --namespace cert-manager --create-namespace --version v1.21.3 \
  --set crds.enabled=true
kubectl -n cert-manager rollout status deployment/cert-manager-webhook
```

(v1.21.3 is the version cert-manager's install page listed when this guide was written; check <https://cert-manager.io/docs/installation/helm/> for a newer one.)

**2. Two "issuers".** Use **staging** first: Let's Encrypt's real server limits repeated failures, and a staging certificate is not trusted by browsers but proves the whole chain works.

**`k8s/ingress/40-issuers.yaml`**

```yaml
# Two Let's Encrypt accounts. Use "staging" first (browsers don't trust it, but it has no strict rate limits).
# The solver answers the HTTP-01 challenge by creating a temporary Ingress handled by Traefik.
apiVersion: cert-manager.io/v1
kind: ClusterIssuer
metadata:
  name: letsencrypt-staging
spec:
  acme:
    server: https://acme-staging-v02.api.letsencrypt.org/directory
    email: YOUR_EMAIL
    privateKeySecretRef:
      name: letsencrypt-staging-account
    solvers:
      - http01:
          ingress:
            ingressClassName: traefik
---
apiVersion: cert-manager.io/v1
kind: ClusterIssuer
metadata:
  name: letsencrypt-prod
spec:
  acme:
    server: https://acme-v02.api.letsencrypt.org/directory
    email: YOUR_EMAIL
    privateKeySecretRef:
      name: letsencrypt-prod-account
    solvers:
      - http01:
          ingress:
            ingressClassName: traefik
```

```bash
sed -i 's#YOUR_EMAIL#<you@example.com>#' k8s/ingress/40-issuers.yaml
```

**3. Apply, in this order** (the app from §7.2–§7.4 should already be running):

```bash
kubectl apply -f k8s/ingress/40-issuers.yaml
kubectl apply -f k8s/ingress/50-ingress.yaml     # the annotation triggers the certificate request
kubectl -n crud get ingress,certificate
kubectl -n crud get certificate -w               # READY turns True after ~1 minute (Ctrl+C to stop)
```

You never write a `Certificate` yourself: because the Ingress has the `cert-manager.io/cluster-issuer` annotation and a `tls:` block, cert-manager creates it for you.

**4. Switch to a real certificate.** Once the staging one is `READY`, change the annotation to `letsencrypt-prod`, delete the staging Secret so a new certificate is requested, and wait again:

```bash
sed -i 's#cluster-issuer: letsencrypt-staging#cluster-issuer: letsencrypt-prod#' k8s/ingress/50-ingress.yaml
kubectl apply -f k8s/ingress/50-ingress.yaml
kubectl -n crud delete secret crud-tls
kubectl -n crud get certificate -w
curl -I https://crud.YOUR_DOMAIN/health          # 200, and no certificate warning
```

(While you test with staging, use `curl -k`, because browsers and curl don't trust the staging CA.)

### 7.7 Apply & test

```bash
kubectl apply -f k8s/00-namespace.yaml
# create the Secret ONCE: run the `kubectl create secret` command from §7.1 (nothing to apply from a file)
kubectl -n crud get secret app-secret                 # confirm it exists before the app starts
kubectl apply -f k8s/10-mongo.yaml
kubectl -n crud rollout status statefulset/mongo
kubectl apply -f k8s/20-app.yaml -f k8s/30-hpa.yaml
kubectl -n crud get all

# entrance + HTTPS: DNS record, then §7.5 and §7.6
kubectl -n crud get ingress,certificate

curl https://crud.YOUR_DOMAIN/health                   # {"status":"ok"}   (add -k while using the staging certificate)
```

Then repeat the register/login/items `curl` commands from section 1, replacing `localhost:3000` with `https://crud.YOUR_DOMAIN`.

If something doesn't work, see "Common failures" in §11.

**Update the app (rolling update) / rollback**

```bash
kubectl -n crud set image deployment/crud-app api=youruser/crud-app:1.1
kubectl -n crud rollout status deployment/crud-app
kubectl -n crud rollout undo deployment/crud-app
```

**Scale manually**

```bash
kubectl -n crud scale deployment crud-app --replicas=4   # HPA will override within its min/max
```

---

## 8. Ingress vs Gateway API

Both do the same job: **send traffic from outside the cluster to a Service inside it**. Everything behind them (Deployment, Service, Pods) is identical. The difference is *how you describe the entrance*.

### 8.1 Side by side

| | **Ingress** (`networking.k8s.io/v1`) | **Gateway API** (`gateway.networking.k8s.io/v1`) |
|---|---|---|
| **Objects** | One: `Ingress` (+ an `IngressClass` naming the controller) | Three roles: `GatewayClass` (which controller), `Gateway` (the entrance), `HTTPRoute` (the rules). Also `GRPCRoute`, `TLSRoute`, `ReferenceGrant`… |
| **Who owns what** | One object holds hosts, paths, TLS and controller settings, so one team edits it all | Split by role: infrastructure/cluster operators own `GatewayClass` and `Gateway` (ports, hostnames, certificates), app developers own their `HTTPRoute` |
| **Features beyond host + path** | Not in the API. Each controller invented **annotations** (`nginx.ingress.kubernetes.io/...`, `traefik.ingress.kubernetes.io/...`) | Typed fields: header/query/method matches, **redirects**, **rewrites**, header changes, **weighted traffic splitting**, request mirroring |
| **Portability** | Annotations don't move between controllers, so switching controller means rewriting them | The same YAML works on any conformant controller (the project publishes conformance tests) |
| **Protocols** | HTTP(S) only | HTTP, gRPC, TLS passthrough, and TCP/UDP (the latter in the experimental channel) |
| **TLS** | A `tls:` block in each Ingress | A property of the **Gateway listener**: operators control certificates, apps just attach routes |
| **Sharing one entrance** | Each app has its own Ingress; they merge inside the controller | One `Gateway` can serve routes from **many namespaces**, controlled by `allowedRoutes` |
| **Cross-namespace backends** | Not possible: the backend Service must be in the Ingress's namespace | Possible with a `ReferenceGrant` in the target namespace |
| **Status/debugging** | Minimal (`ADDRESS`) | Conditions on every object: `Accepted`, `Programmed`, `ResolvedRefs`, per listener and per route |
| **Status of the API** | Stable and still supported, but **feature-frozen**: new capabilities are going to Gateway API | GA for the core HTTP features, actively developed |
| **cert-manager** | Works out of the box (annotation on the Ingress) | Works, but must be switched on (`enableGatewayAPI`) and uses a `gatewayHTTPRoute` solver |

The same intent, side by side:

```yaml
# Ingress: host, path and TLS in one object
spec:
  ingressClassName: traefik
  tls: [{ hosts: [crud.example.com], secretName: crud-tls }]
  rules:
    - host: crud.example.com
      http: { paths: [{ path: /, pathType: Prefix, backend: { service: { name: crud-app, port: { number: 80 } } } }] }
```

```yaml
# Gateway API: the Gateway (operators) owns ports, hostname and certificate ...
kind: Gateway
spec:
  gatewayClassName: traefik
  listeners:
    - { name: https, protocol: HTTPS, port: 8443, hostname: crud.example.com,
        tls: { mode: Terminate, certificateRefs: [{ name: crud-tls }] } }
---
# ... and the HTTPRoute (developers) owns the routing
kind: HTTPRoute
spec:
  parentRefs: [{ name: web, sectionName: https }]
  hostnames: [crud.example.com]
  rules:
    - backendRefs: [{ name: crud-app, port: 80 }]
```

And the kind of thing only Gateway API can say **without annotations**, a 90/10 canary split (illustration, not part of this deployment):

```yaml
rules:
  - backendRefs:
      - { name: crud-app,    port: 80, weight: 90 }
      - { name: crud-app-v2, port: 80, weight: 10 }
```

### 8.2 Which should you use?

- **Gateway API** for anything new, anything with more than one app or team, or when you need redirects, rewrites or traffic splitting without annotations. It is where the ecosystem is moving: for example the widely used **ingress-nginx** controller was retired in March 2026, and the Kubernetes project released **Ingress2Gateway 1.0** to help people move.
- **Ingress** is still fine for **one simple app** on a controller you already run and understand, or when a tool you depend on only speaks Ingress. It is not going away, it just isn't growing.
- You don't have to choose forever: in k3s's Traefik **both providers can run at the same time**, which is what makes the migration in §9 smooth.

---

## 9. Migrate from Ingress to Gateway API

Starting point: the app from §7 is live at `https://crud.YOUR_DOMAIN` through an **Ingress** with a Let's Encrypt certificate. Goal: the same site served by a **Gateway + HTTPRoute**, without a long outage.

Traefik can run its **Ingress provider and its Gateway provider side by side**, so we don't switch controllers: we add a second entrance, test it, and then move the real hostname over.

### 9.1 The plan

| Phase | What happens | Users notice |
|---|---|---|
| **A** (done in §7) | Ingress live on `crud.YOUR_DOMAIN`, certificate from the Ingress issuers | Nothing |
| **B** | Turn on the Gateway provider in Traefik and the Gateway support in cert-manager (§9.2, §9.3) | Traefik restarts (a few seconds) |
| **C** | Create a Gateway + HTTPRoute for a **test hostname** `crud-gw.YOUR_DOMAIN`, with its own certificate, and test it (§9.4) | Nothing: the old hostname is untouched |
| **D** | **Cut over**: delete the Ingress, point the Gateway at `crud.YOUR_DOMAIN` (§9.5) | Seconds, at most a certificate re-issue behind the scenes |
| **E** | Clean up the old issuers and files (§9.6) | Nothing |

**Why a test hostname?** If an Ingress and a Gateway both claim `crud.YOUR_DOMAIN` on the same Traefik entrypoints, which one answers is not something to rely on. A separate name lets you test the new path for real while the old one keeps serving.

### 9.2 Phase B: turn on the Gateway API in Traefik

**Step 0: a DNS record for the test host.** Create an **A record** `crud-gw.YOUR_DOMAIN` → `MASTER_PUB`. Check: `dig +short crud-gw.YOUR_DOMAIN`.

**Step 1: are the Gateway API CRDs installed?** Gateway, HTTPRoute and friends are custom resources, so their definitions (CRDs) must exist. Recent k3s installs them together with Traefik. Check:

```bash
kubectl get crd gateways.gateway.networking.k8s.io httproutes.gateway.networking.k8s.io
```

If it says `NotFound`, install the standard set (v1.4.0 is the version Traefik documents compatibility with):

```bash
kubectl apply -f https://github.com/kubernetes-sigs/gateway-api/releases/download/v1.4.0/standard-install.yaml
```

**Step 2: switch the Gateway API provider on in Traefik.** k3s manages Traefik with Helm. You change its settings with a `HelmChartConfig` (never by editing its files). Only the Gateway provider is added; the Ingress provider stays on.

**`k8s/gateway/05-traefik-gateway.yaml`**

```yaml
# Switches on the Gateway API provider of the Traefik that k3s already runs.
# The Ingress provider stays on, so existing Ingresses keep working.
apiVersion: helm.cattle.io/v1
kind: HelmChartConfig
metadata:
  name: traefik
  namespace: kube-system
spec:
  valuesContent: |-
    providers:
      kubernetesGateway:
        enabled: true
```

```bash
kubectl apply -f k8s/gateway/05-traefik-gateway.yaml
kubectl -n kube-system rollout status deployment/traefik     # Traefik restarts with the new setting
kubectl get gatewayclass                                      # traefik   traefik.io/gateway-controller   True
curl -I https://crud.YOUR_DOMAIN/health                       # the Ingress keeps working
```

`ACCEPTED True` on the `traefik` GatewayClass means Traefik is now watching for Gateways.

**Step 3: find the ports Traefik listens on.** A Gateway's listener ports must match Traefik's *entrypoints*, which are **internal** ports (not 80/443; the Service maps 80→8000 and 443→8443):

```bash
kubectl -n kube-system get deployment traefik -o yaml | grep -i entrypoints
# expect:  --entryPoints.web.address=:8000/tcp   and   --entryPoints.websecure.address=:8443/tcp
```

The YAML below uses `8000` and `8443`. If your output shows different numbers, use those.

### 9.3 Phase B: teach cert-manager about Gateways

In §7.6 cert-manager was installed **without** Gateway support. Turn it on (the Gateway API CRDs from Step 1 must exist first), and restart cert-manager so it picks the setting up:

```bash
helm upgrade cert-manager jetstack/cert-manager \
  --namespace cert-manager --version v1.21.3 \
  --reuse-values \
  --set config.apiVersion=controller.config.cert-manager.io/v1alpha1 \
  --set config.kind=ControllerConfiguration \
  --set config.enableGatewayAPI=true
kubectl -n cert-manager rollout status deployment/cert-manager
```

Then add **new issuers** whose HTTP-01 challenge is answered through the Gateway's `http` listener (a temporary `HTTPRoute`) instead of a temporary Ingress. They have different names (`letsencrypt-gw-…`), so the Ingress issuers keep working during the migration.

**`k8s/gateway/40-issuers.yaml`**

```yaml
# Same two Let's Encrypt accounts, but the HTTP-01 challenge is answered through the Gateway's "http" listener.
# Different names from the Ingress issuers, so both can exist while you migrate.
apiVersion: cert-manager.io/v1
kind: ClusterIssuer
metadata:
  name: letsencrypt-gw-staging
spec:
  acme:
    server: https://acme-staging-v02.api.letsencrypt.org/directory
    email: YOUR_EMAIL
    privateKeySecretRef:
      name: letsencrypt-gw-staging-account
    solvers:
      - http01:
          gatewayHTTPRoute:
            parentRefs:
              - kind: Gateway
                name: web
                namespace: crud
                sectionName: http
---
apiVersion: cert-manager.io/v1
kind: ClusterIssuer
metadata:
  name: letsencrypt-gw-prod
spec:
  acme:
    server: https://acme-v02.api.letsencrypt.org/directory
    email: YOUR_EMAIL
    privateKeySecretRef:
      name: letsencrypt-gw-prod-account
    solvers:
      - http01:
          gatewayHTTPRoute:
            parentRefs:
              - kind: Gateway
                name: web
                namespace: crud
                sectionName: http
```

```bash
sed -i 's#YOUR_EMAIL#<you@example.com>#' k8s/gateway/40-issuers.yaml
kubectl apply -f k8s/gateway/40-issuers.yaml
```

### 9.4 Phase C: a Gateway on a test hostname

This is the Gateway + HTTPRoute for **`crud-gw.YOUR_DOMAIN`**, next to the live Ingress. It points at the **same Service** (`crud-app`), so there is nothing new to deploy.

**`k8s/gateway/50-gateway-test.yaml`**

```yaml
# STEP 2 of the migration: a second entrance on a TEST hostname, next to the live Ingress.
apiVersion: gateway.networking.k8s.io/v1
kind: Gateway
metadata:
  name: web
  namespace: crud
  annotations:
    cert-manager.io/cluster-issuer: letsencrypt-gw-prod
spec:
  gatewayClassName: traefik
  listeners:
    - name: http                      # plain HTTP: also used by Let's Encrypt to verify the domain
      protocol: HTTP
      port: 8000                      # = Traefik's "web" entrypoint (public port 80)
      allowedRoutes: { namespaces: { from: Same } }
    - name: https
      protocol: HTTPS
      port: 8443                      # = Traefik's "websecure" entrypoint (public port 443)
      hostname: crud-gw.YOUR_DOMAIN
      tls:
        mode: Terminate               # Traefik decrypts; the app itself stays plain HTTP
        certificateRefs:
          - name: crud-gw-tls         # Secret that cert-manager creates and renews
      allowedRoutes: { namespaces: { from: Same } }
---
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: crud-app
  namespace: crud
spec:
  parentRefs:
    - name: web
      sectionName: https              # attach to the HTTPS listener
  hostnames: ["crud-gw.YOUR_DOMAIN"]
  rules:
    - matches:
        - path: { type: PathPrefix, value: / }
      backendRefs:
        - name: crud-app              # the same Service the Ingress uses
          port: 80
```

| Field | Meaning |
|---|---|
| `gatewayClassName: traefik` | Handled by Traefik |
| annotation `cert-manager.io/cluster-issuer` | cert-manager creates a certificate for the HTTPS listener (this one uses the **prod** gateway issuer directly, because you already proved the Let's Encrypt chain in §7.6) |
| `listeners[].port` | The Traefik entrypoint port (§9.2 Step 3) |
| `tls.mode: Terminate` | HTTPS ends at the Gateway |
| `certificateRefs` | The TLS Secret. Until cert-manager creates it, the HTTPS listener reports "invalid certificate": that is expected |
| `allowedRoutes … from: Same` | Only routes in the **same namespace** may attach |
| `parentRefs` + `sectionName` | Which Gateway and which listener this route belongs to |
| `backendRefs` | The Service and its port (80, not the container's 3000) |

```bash
sed -i 's#YOUR_DOMAIN#<example.com>#' k8s/gateway/50-gateway-test.yaml        # macOS: sed -i '' ...
kubectl apply -f k8s/gateway/50-gateway-test.yaml
kubectl -n crud get gateway,httproute,certificate
kubectl -n crud get certificate -w               # crud-gw-tls READY turns True after ~1 minute
```

Both entrances now work at the same time:

```bash
curl -I https://crud.YOUR_DOMAIN/health          # through the Ingress   -> 200
curl -I https://crud-gw.YOUR_DOMAIN/health       # through the Gateway   -> 200
```

Run the register/login/items requests from §1 against `crud-gw.YOUR_DOMAIN` too. Don't continue until it works.

### 9.5 Phase D: cut over

The same Gateway (`web`) and route (`crud-app`) are reused: the new file only changes the hostname to `crud.YOUR_DOMAIN` and the certificate Secret to `crud-tls`, **the Secret that already holds a valid certificate for that name**.

**`k8s/gateway/60-gateway.yaml`**

```yaml
# STEP 3 of the migration (cut-over) and the final state: the Gateway now serves the real hostname.
apiVersion: gateway.networking.k8s.io/v1
kind: Gateway
metadata:
  name: web
  namespace: crud
  annotations:
    cert-manager.io/cluster-issuer: letsencrypt-gw-prod
spec:
  gatewayClassName: traefik
  listeners:
    - name: http                      # plain HTTP: also used by Let's Encrypt to verify the domain
      protocol: HTTP
      port: 8000                      # = Traefik's "web" entrypoint (public port 80)
      allowedRoutes: { namespaces: { from: Same } }
    - name: https
      protocol: HTTPS
      port: 8443                      # = Traefik's "websecure" entrypoint (public port 443)
      hostname: crud.YOUR_DOMAIN
      tls:
        mode: Terminate               # Traefik decrypts; the app itself stays plain HTTP
        certificateRefs:
          - name: crud-tls         # Secret that cert-manager creates and renews
      allowedRoutes: { namespaces: { from: Same } }
---
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: crud-app
  namespace: crud
spec:
  parentRefs:
    - name: web
      sectionName: https              # attach to the HTTPS listener
  hostnames: ["crud.YOUR_DOMAIN"]
  rules:
    - matches:
        - path: { type: PathPrefix, value: / }
      backendRefs:
        - name: crud-app              # the same Service the Ingress uses
          port: 80
```

```bash
sed -i 's#YOUR_DOMAIN#<example.com>#' k8s/gateway/60-gateway.yaml

# 1. Remove the Ingress. cert-manager's Certificate "crud-tls" belongs to it and goes with it; the TLS Secret stays.
kubectl -n crud delete ingress crud-app
kubectl -n crud wait --for=delete certificate/crud-tls --timeout=60s

# 2. Point the Gateway at the real hostname
kubectl apply -f k8s/gateway/60-gateway.yaml
kubectl -n crud get gateway,httproute,certificate

# 3. Check
curl -I https://crud.YOUR_DOMAIN/health          # 200, served by the Gateway now

# 4. Remove the test certificate
kubectl -n crud delete certificate crud-gw-tls --ignore-not-found
kubectl -n crud delete secret crud-gw-tls --ignore-not-found
```

What to expect: the Ingress is gone and the route is on the Gateway within seconds, because the old certificate Secret is still there and the Gateway listener now references it. cert-manager creates a new `Certificate` for the listener; if it decides the existing Secret doesn't match (for example because a different issuer is named), it requests a new certificate (about a minute) and **keeps serving the old one until the new one is ready**. If you can't accept even that risk, do the cut-over in a quiet period and keep a terminal on `kubectl -n crud get certificate -w`.

> The `crud-gw.YOUR_DOMAIN` DNS record is no longer needed. Delete it when you like.

### 9.6 Phase E: clean up

```bash
kubectl -n crud get certificate crud-tls -o jsonpath='{.spec.issuerRef.name}{"\n"}'   # letsencrypt-gw-prod
kubectl delete -f k8s/ingress/40-issuers.yaml        # the Ingress issuers are no longer used
```

- In your repository, **delete `k8s/ingress/50-ingress.yaml` and `k8s/ingress/40-issuers.yaml`** (or keep them in an `archive/` folder) so nobody applies them again.
- **Renewals** now go through the Gateway: cert-manager renews the certificate about 30 days before expiry, using the `http` listener on port 80. **Keep the `http` listener and port 80 open.**
- **Optional: redirect HTTP → HTTPS**, only *after* the certificate is `READY`, so it can't get in the way of validation:

**`k8s/optional/70-http-to-https.yaml`**

```yaml
# Gateway flavour. Apply this only AFTER the certificate is READY.
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: http-to-https
  namespace: crud
spec:
  parentRefs:
    - name: web
      sectionName: http
  hostnames: ["crud.YOUR_DOMAIN"]
  rules:
    - filters:
        - type: RequestRedirect
          requestRedirect:
            scheme: https
```

```bash
sed -i 's#YOUR_DOMAIN#<example.com>#' k8s/optional/70-http-to-https.yaml
kubectl apply -f k8s/optional/70-http-to-https.yaml
```

### 9.7 Rolling back

If the Gateway misbehaves after the cut-over, put the Ingress back:

```bash
kubectl delete -f k8s/gateway/60-gateway.yaml
sed -i 's#cluster-issuer: letsencrypt-staging#cluster-issuer: letsencrypt-prod#' k8s/ingress/50-ingress.yaml
kubectl apply -f k8s/ingress/40-issuers.yaml -f k8s/ingress/50-ingress.yaml   # (if you already deleted the Ingress issuers)
curl -I https://crud.YOUR_DOMAIN/health
```

Before phase D, rolling back is just `kubectl delete -f k8s/gateway/50-gateway-test.yaml`: nothing else changed.

### 9.8 Bigger migrations: Ingress2Gateway

This guide has one Ingress, so writing the Gateway by hand is quicker than learning a tool. If you have **many Ingresses with controller-specific annotations**, look at **Ingress2Gateway** (a Kubernetes project, 1.0 released in March 2026). It reads your Ingress objects and generates Gateway API YAML, and reports annotations it cannot translate. Treat its output as a draft and run the same side-by-side test as above. (I did not run it for this guide.)

---

## 10. Helm: package the deployment as a chart

In §7 you applied six YAML files and edited domain names with `sed`. **Helm** is Kubernetes' package manager: it bundles those files into a **chart** with a few **values** you can change, and installs it as a named **release** that you can upgrade and roll back with one command.

### 10.1 The vocabulary

| Term | Meaning |
|---|---|
| **Chart** | A folder: YAML **templates** + default **values** + metadata. Like a package |
| **Values** | The settings of a chart (`values.yaml`, `-f myfile.yaml`, `--set key=value`). They fill in the templates |
| **Release** | One installation of a chart in a cluster, with a name (`crud-app`). Install the same chart twice with different names to get two copies |
| **Revision** | A numbered version of a release. Every `install`/`upgrade`/`rollback` makes a new one, so you can go back |
| **Repository** | A place that serves charts (we used `jetstack` for cert-manager) |

Helm stores each release's state as a **Secret** in the release's namespace (`sh.helm.release.v1.crud-app.v1`), so the history lives in the cluster itself.

### 10.2 How templating works

A template is a normal Kubernetes YAML file with `{{ ... }}` holes that Helm fills in with Go's template language:

| You write | Result |
|---|---|
| `{{ .Values.host }}` | The value `host` from `values.yaml` / `--set` |
| `{{ .Release.Name }}`, `{{ .Release.Namespace }}` | The release's name and namespace |
| `{{ .Chart.AppVersion }}` | A field of `Chart.yaml` |
| `{{- if eq .Values.exposure.type "ingress" }} … {{- end }}` | Include this block only when the condition is true (this is how one chart makes an Ingress **or** a Gateway) |
| `{{ include "crud.labels" . \| nindent 4 }}` | Paste a named snippet (from `_helpers.tpl`) indented by 4 spaces |
| `{{ toYaml .Values.resources \| nindent 12 }}` | Turn a whole values block into YAML |
| `{{ required "message" .Values.existingSecret }}` | Stop with that message if the value is empty |
| `{{ ternary "https" "http" .Values.tls.enabled }}` | `https` if true, else `http` |

`{{-` removes the blank space before the tag, which keeps the YAML tidy. You can always **look at the result** with `helm template`.

### 10.3 The chart

```
helm/crud-app/
├── Chart.yaml            name, chart version, app version
├── values.yaml           every setting and its default
└── templates/
    ├── _helpers.tpl      shared names and labels
    ├── deployment.yaml   the API
    ├── service.yaml      ClusterIP Service in front of it
    ├── hpa.yaml          autoscaling (if autoscaling.enabled)
    ├── mongo.yaml        headless Service + StatefulSet (if mongo.enabled)
    ├── ingress.yaml      only if exposure.type = ingress
    ├── gateway.yaml      only if exposure.type = gateway (Gateway + HTTPRoute, + optional redirect)
    ├── NOTES.txt         what Helm prints after install
    └── tests/test-health.yaml    `helm test`: fetches /health through the Service
```

(`helm create crud-app` generates a bigger scaffold; this one is written by hand and kept small.)

**The Secret is not part of the chart.** The chart only references it (`existingSecret: app-secret`), and you create it with `kubectl` exactly as in §7.1. Values files are meant to be committed to Git; secrets must never be in them. Likewise the **ClusterIssuers** are cluster-wide, installed once (§7.6 or §9.3), not per app.

**`helm/crud-app/Chart.yaml`**

```yaml
apiVersion: v2
name: crud-app
description: Node.js CRUD API (Express + JWT + Mongoose) with MongoDB, exposed by an Ingress or a Gateway API route
type: application
version: 0.1.0          # version of the CHART (bump when templates change)
appVersion: "1.0"       # version of the APP (the image tag, informational)
```

**`helm/crud-app/values.yaml`**

```yaml
# ---- the app --------------------------------------------------------------------------------
image:
  repository: youruser/crud-app
  tag: "1.0"
  pullPolicy: IfNotPresent
replicaCount: 2                   # ignored when autoscaling.enabled is true
containerPort: 3000
# Name of a Secret you create with `kubectl create secret` (JWT_SECRET, MONGO_URI). Never put secrets in values.
existingSecret: app-secret
resources:
  requests: { cpu: 100m, memory: 128Mi }
  limits:   { cpu: 500m, memory: 256Mi }
autoscaling:
  enabled: true
  minReplicas: 2
  maxReplicas: 6
  targetCPUUtilizationPercentage: 60

# ---- MongoDB (one pod, fine for learning; use Atlas or a replica set for real data) --------------
mongo:
  enabled: true
  image: mongo:7
  storage: 2Gi
  storageClassName: local-path
  resources:
    requests: { cpu: 100m, memory: 256Mi }

# ---- how the world reaches the app ---------------------------------------------------------------
exposure:
  type: ingress                   # ingress | gateway | none
host: crud.example.com            # set with --set host=...
tls:
  enabled: true
  clusterIssuer: letsencrypt-staging   # ingress mode: letsencrypt-staging / -prod   gateway mode: letsencrypt-gw-staging / -gw-prod
  secretName: crud-tls
ingress:
  className: traefik
gateway:
  name: web                      # must match the Gateway name in the issuer's solver (k8s/gateway/40-issuers.yaml)
  httpPort: 8000                  # Traefik's internal "web" entrypoint
  httpsPort: 8443                 # Traefik's internal "websecure" entrypoint
  redirectHttpToHttps: false      # turn on only AFTER the certificate is Ready
```

**`helm/crud-app/templates/_helpers.tpl`**

```
{{/* The release name is used as the base name of every object: `helm install crud-app ...` gives Deployment "crud-app". */}}
{{- define "crud.name" -}}
{{- .Release.Name | trunc 53 | trimSuffix "-" -}}
{{- end -}}

{{/* Labels put on everything we create */}}
{{- define "crud.labels" -}}
app.kubernetes.io/name: {{ include "crud.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ .Chart.Name }}-{{ .Chart.Version }}
{{- end -}}

{{/* Labels that decide which pods a Service / Deployment selects. Must never change after install. */}}
{{- define "crud.selector" -}}
app: {{ include "crud.name" . }}
{{- end -}}
```

**`helm/crud-app/templates/deployment.yaml`**

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: {{ include "crud.name" . }}
  labels:
    {{- include "crud.labels" . | nindent 4 }}
spec:
  {{- if not .Values.autoscaling.enabled }}
  replicas: {{ .Values.replicaCount }}
  {{- end }}
  selector:
    matchLabels:
      {{- include "crud.selector" . | nindent 6 }}
  template:
    metadata:
      labels:
        {{- include "crud.selector" . | nindent 8 }}
    spec:
      containers:
        - name: api
          image: "{{ .Values.image.repository }}:{{ .Values.image.tag }}"
          imagePullPolicy: {{ .Values.image.pullPolicy }}
          ports:
            - containerPort: {{ .Values.containerPort }}
          envFrom:
            - secretRef:
                name: {{ required "existingSecret is required: create it with kubectl first" .Values.existingSecret }}
          resources:
            {{- toYaml .Values.resources | nindent 12 }}
          readinessProbe:
            httpGet: { path: /health, port: {{ .Values.containerPort }} }
            initialDelaySeconds: 5
          livenessProbe:
            httpGet: { path: /health, port: {{ .Values.containerPort }} }
            initialDelaySeconds: 15
```

**`helm/crud-app/templates/service.yaml`**

```yaml
apiVersion: v1
kind: Service
metadata:
  name: {{ include "crud.name" . }}
  labels:
    {{- include "crud.labels" . | nindent 4 }}
spec:
  selector:
    {{- include "crud.selector" . | nindent 4 }}
  ports:
    - port: 80
      targetPort: {{ .Values.containerPort }}
```

**`helm/crud-app/templates/hpa.yaml`**

```yaml
{{- if .Values.autoscaling.enabled }}
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  name: {{ include "crud.name" . }}
  labels:
    {{- include "crud.labels" . | nindent 4 }}
spec:
  scaleTargetRef:
    apiVersion: apps/v1
    kind: Deployment
    name: {{ include "crud.name" . }}
  minReplicas: {{ .Values.autoscaling.minReplicas }}
  maxReplicas: {{ .Values.autoscaling.maxReplicas }}
  metrics:
    - type: Resource
      resource:
        name: cpu
        target:
          type: Utilization
          averageUtilization: {{ .Values.autoscaling.targetCPUUtilizationPercentage }}
{{- end }}
```

**`helm/crud-app/templates/mongo.yaml`**

```yaml
{{- if .Values.mongo.enabled }}
{{- /* Fixed name "mongo" on purpose: the MONGO_URI in your Secret points at mongo-0.mongo.<namespace>.svc */}}
apiVersion: v1
kind: Service
metadata:
  name: mongo
  labels:
    {{- include "crud.labels" . | nindent 4 }}
spec:
  clusterIP: None
  selector:
    app: {{ include "crud.name" . }}-mongo
  ports:
    - port: 27017
---
apiVersion: apps/v1
kind: StatefulSet
metadata:
  name: mongo
  labels:
    {{- include "crud.labels" . | nindent 4 }}
spec:
  serviceName: mongo
  replicas: 1
  selector:
    matchLabels:
      app: {{ include "crud.name" . }}-mongo
  template:
    metadata:
      labels:
        app: {{ include "crud.name" . }}-mongo
    spec:
      containers:
        - name: mongo
          image: {{ .Values.mongo.image }}
          ports:
            - containerPort: 27017
          volumeMounts:
            - name: data
              mountPath: /data/db
          resources:
            {{- toYaml .Values.mongo.resources | nindent 12 }}
  volumeClaimTemplates:
    - metadata:
        name: data
      spec:
        accessModes: ["ReadWriteOnce"]
        storageClassName: {{ .Values.mongo.storageClassName }}
        resources:
          requests:
            storage: {{ .Values.mongo.storage }}
{{- end }}
```

**`helm/crud-app/templates/ingress.yaml`**

```yaml
{{- if eq .Values.exposure.type "ingress" }}
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: {{ include "crud.name" . }}
  labels:
    {{- include "crud.labels" . | nindent 4 }}
  {{- if .Values.tls.enabled }}
  annotations:
    cert-manager.io/cluster-issuer: {{ .Values.tls.clusterIssuer }}
  {{- end }}
spec:
  ingressClassName: {{ .Values.ingress.className }}
  {{- if .Values.tls.enabled }}
  tls:
    - hosts: [{{ .Values.host | quote }}]
      secretName: {{ .Values.tls.secretName }}
  {{- end }}
  rules:
    - host: {{ .Values.host | quote }}
      http:
        paths:
          - path: /
            pathType: Prefix
            backend:
              service:
                name: {{ include "crud.name" . }}
                port:
                  number: 80
{{- end }}
```

**`helm/crud-app/templates/gateway.yaml`**

```yaml
{{- if eq .Values.exposure.type "gateway" }}
apiVersion: gateway.networking.k8s.io/v1
kind: Gateway
metadata:
  name: {{ .Values.gateway.name }}
  labels:
    {{- include "crud.labels" . | nindent 4 }}
  {{- if .Values.tls.enabled }}
  annotations:
    cert-manager.io/cluster-issuer: {{ .Values.tls.clusterIssuer }}
  {{- end }}
spec:
  gatewayClassName: traefik
  listeners:
    - name: http
      protocol: HTTP
      port: {{ .Values.gateway.httpPort }}
      allowedRoutes: { namespaces: { from: Same } }
    {{- if .Values.tls.enabled }}
    - name: https
      protocol: HTTPS
      port: {{ .Values.gateway.httpsPort }}
      hostname: {{ .Values.host | quote }}
      tls:
        mode: Terminate
        certificateRefs:
          - name: {{ .Values.tls.secretName }}
      allowedRoutes: { namespaces: { from: Same } }
    {{- end }}
---
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: {{ include "crud.name" . }}
  labels:
    {{- include "crud.labels" . | nindent 4 }}
spec:
  parentRefs:
    - name: {{ .Values.gateway.name }}
      sectionName: {{ ternary "https" "http" .Values.tls.enabled }}
  hostnames: [{{ .Values.host | quote }}]
  rules:
    - matches:
        - path: { type: PathPrefix, value: / }
      backendRefs:
        - name: {{ include "crud.name" . }}
          port: 80
{{- if and .Values.tls.enabled .Values.gateway.redirectHttpToHttps }}
---
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: {{ include "crud.name" . }}-http-to-https
  labels:
    {{- include "crud.labels" . | nindent 4 }}
spec:
  parentRefs:
    - name: {{ .Values.gateway.name }}
      sectionName: http
  hostnames: [{{ .Values.host | quote }}]
  rules:
    - filters:
        - type: RequestRedirect
          requestRedirect:
            scheme: https
{{- end }}
{{- end }}
```

**`helm/crud-app/templates/tests/test-health.yaml`**

```yaml
# `helm test <release>` runs this pod once: it must be able to fetch /health through the Service.
apiVersion: v1
kind: Pod
metadata:
  name: {{ include "crud.name" . }}-test
  labels:
    {{- include "crud.labels" . | nindent 4 }}
  annotations:
    "helm.sh/hook": test
spec:
  restartPolicy: Never
  containers:
    - name: wget
      image: busybox:1.37
      command: ["wget", "-qO-", "http://{{ include "crud.name" . }}/health"]
```

**`helm/crud-app/templates/NOTES.txt`**

```
{{ include "crud.name" . }} is installed in namespace {{ .Release.Namespace }}.

{{- if ne .Values.exposure.type "none" }}
Exposed as: {{ .Values.exposure.type }} -> {{ if .Values.tls.enabled }}https{{ else }}http{{ end }}://{{ .Values.host }}
{{- if .Values.tls.enabled }}
Certificate status:   kubectl -n {{ .Release.Namespace }} get certificate -w
{{- end }}
{{- else }}
Not exposed. Try it with:  kubectl -n {{ .Release.Namespace }} port-forward svc/{{ include "crud.name" . }} 8080:80
{{- end }}
Run the built-in check:   helm test {{ .Release.Name }} -n {{ .Release.Namespace }}
```

Points worth noticing:

- `replicas` is left out of the Deployment when the HPA is on, so a `helm upgrade` doesn't reset the number of pods the autoscaler chose.
- `selector` labels (`app: <release>`) are separate from the descriptive labels, because a Deployment's selector **can never change** after the first install.
- Mongo's objects are named `mongo` on purpose: the `MONGO_URI` in your Secret points at `mongo-0.mongo.<namespace>.svc.cluster.local`. Set `mongo.enabled=false` to use MongoDB Atlas instead (then put the Atlas string in `MONGO_URI`).
- The Gateway's name defaults to `web`, because the issuer's solver in `k8s/gateway/40-issuers.yaml` refers to a Gateway called `web` in namespace `crud`.

### 10.4 Install Helm and check the chart

```bash
# https://helm.sh/docs/intro/install/    (macOS: brew install helm)
helm version
helm lint helm/crud-app --strict --set host=crud.YOUR_DOMAIN     # catches mistakes in the chart
helm template crud-app helm/crud-app -n crud --set host=crud.YOUR_DOMAIN | less     # print the YAML that WOULD be applied
```

`helm template` renders locally, with no cluster involved. Compare it with the files in §7: it is the same YAML.

### 10.5 Deploy with Helm

**Prerequisites:** the cluster (§4), the pushed image (§2), cert-manager and issuers (§7.6 for an Ingress, §9.3 for a Gateway), the DNS record, and a **Secret created with `kubectl`**:

```bash
kubectl apply -f k8s/00-namespace.yaml
# the Secret: use the `kubectl create secret` command from §7.1 (never a file)
kubectl -n crud get secret app-secret
```

Put the non-secret settings in a values file (safe to commit):

**`helm/values-prod.example.yaml`**

```yaml
# Only NON-secret settings live in a values file, so it is safe to keep in Git.
image:
  repository: youruser/crud-app
  tag: "1.0"
host: crud.example.com
exposure:
  type: ingress                  # change to "gateway" in section 10.7
tls:
  clusterIssuer: letsencrypt-staging
  secretName: crud-tls
```

```bash
cp helm/values-prod.example.yaml helm/values-prod.yaml      # then edit host, image, email...

helm install crud-app helm/crud-app -n crud -f helm/values-prod.yaml --wait --timeout 5m
helm test crud-app -n crud                                   # runs the /health check pod
helm status crud-app -n crud
helm get values crud-app -n crud                             # the values this release was installed with
helm get manifest crud-app -n crud                           # the YAML Helm applied
kubectl -n crud get all,ingress,certificate
```

| Part | Meaning |
|---|---|
| `crud-app` | The **release name**. Objects are named after it (Deployment `crud-app`) |
| `helm/crud-app` | The chart folder |
| `-n crud` | The namespace |
| `-f file` / `--set a.b=c` | Values. `--set` wins over `-f`, which wins over `values.yaml` |
| `--wait --timeout 5m` | Don't report success until the pods are Ready |

> **Already deployed the plain YAML from §7?** Helm refuses to take over objects it didn't create (`exists and cannot be imported into the current release`). Remove them first: `kubectl delete -f k8s/ingress/50-ingress.yaml -f k8s/30-hpa.yaml -f k8s/20-app.yaml` and `kubectl -n crud delete statefulset mongo`. Deleting the StatefulSet keeps Mongo's volume (`data-mongo-0`), and the chart's StatefulSet has the same name and volume template, so it should re-attach to the same data. Back up first if the data matters. Or just try Helm in a fresh namespace.

### 10.6 Upgrade, roll back, uninstall

```bash
# change a value or the chart, then
helm upgrade crud-app helm/crud-app -n crud -f helm/values-prod.yaml --set image.tag=1.1 --atomic --timeout 5m
helm history crud-app -n crud                 # REVISION  STATUS  CHART  APP VERSION  DESCRIPTION
helm rollback crud-app 1 -n crud              # go back to revision 1 (this creates a new revision)
helm uninstall crud-app -n crud               # removes everything the release created
```

| Flag | Meaning |
|---|---|
| `--atomic` | If the upgrade fails or the pods never become Ready, **roll back automatically** (it implies `--wait`) |
| `--set image.tag=1.1` | A new image, with no YAML edited |

`helm uninstall` doesn't delete Mongo's volume (Kubernetes keeps volumes created from a StatefulSet's `volumeClaimTemplates`): `kubectl -n crud get pvc`. Delete it yourself when you truly want the data gone. The Secret (created by you) is also left alone.

### 10.7 Switch the release from Ingress to Gateway

Because the exposure method is a value, the migration of §9 becomes one `helm upgrade`:

1. Do the **prerequisites** of §9.2 and §9.3 (Gateway provider in Traefik, cert-manager with `enableGatewayAPI`, the `letsencrypt-gw-*` issuers) and make sure DNS is right.
2. Upgrade:

```bash
helm upgrade crud-app helm/crud-app -n crud -f helm/values-prod.yaml \
  --set exposure.type=gateway \
  --set tls.clusterIssuer=letsencrypt-gw-prod \
  --set tls.secretName=crud-gw-tls
kubectl -n crud get gateway,httproute,certificate -w
curl -I https://crud.YOUR_DOMAIN/health
```

3. Later, make it permanent by editing the three values in `helm/values-prod.yaml`. After the certificate is `READY`, add `--set gateway.redirectHttpToHttps=true` for the HTTP → HTTPS redirect.

Helm creates the Gateway and removes the Ingress in the **same** upgrade, so unlike §9 there is **no overlap**. A **new `tls.secretName`** is used on purpose, so the new certificate doesn't clash with the Ingress's `Certificate` object (the same name would be refused). Expect roughly a minute during which the site answers with Traefik's default certificate (a browser warning) until Let's Encrypt has issued the new one. If you can't accept that, use the staged migration in §9, or install a second release with a different `host` first.

### 10.8 Kompose and Helm

`kompose convert -c` writes a chart (`Chart.yaml` and `templates/*.yaml`), but **no `values.yaml`** and nothing templated: it is the same plain YAML as §6 inside a chart folder. To get a real chart, do what §10.3 does: replace the repeated parts with `{{ .Values.… }}`, add `if` blocks for the optional parts, and move the secret out.

### 10.9 Common Helm problems

| Symptom | Likely cause / fix |
|---|---|
| `Error: execution error at (crud-app/templates/deployment.yaml…): existingSecret is required` | The `required` check: set `existingSecret` (the name of the Secret you made with `kubectl`) |
| Pods `CreateContainerConfigError` | That Secret doesn't exist in the release's namespace. Create it, then `kubectl -n crud rollout restart deployment/crud-app` |
| `rendered manifests contain a resource that already exists … cannot be imported into the current release` | Objects with the same names were created by plain `kubectl apply`. Delete them first (§10.5 note) |
| `cannot re-use a name that is still in use` | A release with that name exists: `helm list -A`; use `helm upgrade --install` or pick another name |
| `another operation (install/upgrade/rollback) is in progress` | A previous command was interrupted. `helm history crud-app -n crud`; roll back or `helm uninstall` and retry |
| `UPGRADE FAILED … field is immutable` | You changed something Kubernetes doesn't allow changing in place (a Deployment `selector`, a StatefulSet's `volumeClaimTemplates`). Uninstall and reinstall, or keep those fields stable |
| `--atomic` rolled back | Look at why the pods weren't Ready: `kubectl -n crud describe pod …`, `kubectl -n crud logs …` |
| The site isn't reachable although `helm status` says `deployed` | `deployed` only means Helm applied the YAML. Check the entrance as in §11: `describe ingress` / `describe gateway`, `get certificate` |
| `helm template` works but `install` fails on Gateway/HTTPRoute | The Gateway API CRDs are missing in the cluster (§9.2 Step 1) |

---

## 11. kubectl essentials and debugging

Tip: `alias k=kubectl` and `kubectl config set-context --current --namespace=crud`.

### Inspect
```bash
kubectl cluster-info
kubectl get nodes -o wide
kubectl get pods -n crud -o wide          # -o wide shows node + IP
kubectl get all -n crud
kubectl get pods -A                       # all namespaces
kubectl get pod <pod> -o yaml
kubectl api-resources                     # list resource kinds
kubectl explain deployment.spec           # built-in docs
```

### Create / change / delete
```bash
kubectl apply -f file.yaml                # create or update (declarative)
kubectl delete -f file.yaml
kubectl delete pod <pod> -n crud          # RS/Deployment recreates it
kubectl edit deployment crud-app -n crud
kubectl create secret generic x --from-literal=K=V -n crud
```

### Debug (in rough order of use)
```bash
kubectl get pods -n crud                              # 1. status? Pending / CrashLoopBackOff / ImagePullBackOff?
kubectl describe pod <pod> -n crud                    # 2. Events at bottom explain most failures
kubectl logs <pod> -n crud                            # 3. app logs
kubectl logs <pod> -n crud --previous                 #    logs of the crashed prior container
kubectl logs -f -l app=crud-app -n crud               #    stream logs for all pods with label
kubectl exec -it <pod> -n crud -- sh                  # 4. shell inside the container
kubectl get events -n crud --sort-by=.lastTimestamp   # 5. cluster events
kubectl top nodes && kubectl top pods -n crud         # 6. CPU/mem (metrics-server)
kubectl port-forward svc/crud-app 8080:80 -n crud     # 7. test a service from your laptop
kubectl get endpoints crud-app -n crud                #    empty = selector doesn't match pods / pods not ready
kubectl -n crud describe ingress crud-app             #    Ingress: rules, backends, events
kubectl -n crud describe gateway web                  #    Gateway: look for Accepted/Programmed = True, per-listener status
kubectl -n crud describe httproute crud-app           #    Route: Accepted + ResolvedRefs = True?
kubectl -n crud get certificate,certificaterequest,order,challenge   # HTTPS: where is the certificate stuck?
kubectl -n cert-manager logs deploy/cert-manager      #    cert-manager's own log
kubectl -n kube-system logs deploy/traefik            #    Traefik log (port mismatch errors show here)
kubectl run tmp --rm -it --image=busybox -n crud -- sh   # throwaway pod to test DNS/connectivity
# 8. still unexplained, or a node is NotReady? SSH into the node → §4.6 (crictl ps, journalctl -u k3s-agent, df -h)
```

### Common failures

| Symptom | Likely cause / fix |
|---|---|
| `ImagePullBackOff` | Wrong image name/tag, private repo without pull secret, or wrong CPU arch. |
| `CrashLoopBackOff` | App crashing → `logs --previous`. Often bad `MONGO_URI`/missing env. |
| `Pending` | No node has enough resources, or PVC unbound → `describe pod`. |
| Service unreachable | `get endpoints` empty; label/selector mismatch; readiness probe failing. |
| Traefik answers **`404 page not found`** | No route matches: the `host:` differs from the name you typed, the `ingressClassName` is wrong, or the Service/port is wrong. `describe ingress`, `get endpoints crud-app` |
| Ingress exists but **no certificate / Secret appears** | The `cert-manager.io/cluster-issuer` annotation or the `tls:` block is missing, or the issuer name is misspelled. `describe ingress` and `kubectl -n crud get certificate` |
| Challenge `pending` (Ingress mode) | DNS doesn't point at the server or port 80 is closed. `kubectl -n crud describe challenge`; the issuer must have `ingress: ingressClassName: traefik` |
| Helm problems | See §10.9 |
| Gateway not `Programmed` / "port not matching entrypoint" in Traefik log | Listener `port` ≠ Traefik entrypoint port. Re-check §9.2 Step 3 (8000/8443). |
| `kubectl get gatewayclass` shows nothing or `ACCEPTED: Unknown` | The Gateway API provider isn't enabled (§9.2 Step 2) or the CRDs are missing (Step 1). Check `kubectl -n kube-system logs deploy/traefik`. |
| HTTPRoute `Accepted: False` | `parentRefs` name/sectionName wrong, or the route is in a different namespace than the Gateway (`from: Same`). |
| Certificate stays `READY: False` | `kubectl -n crud describe challenge`: DNS doesn't point at the server, **port 80 is closed** in the firewall, or the issuer's `parentRefs` doesn't match the Gateway. cert-manager never created anything? It was installed without `enableGatewayAPI=true` (§9.3). |
| Browser says "not secure" but the certificate is issued | It's the **staging** certificate. Switch to `letsencrypt-prod` (§7.6 Step 4). |
| Rate-limit error from Let's Encrypt | You retried too often against production. Wait, and test with `letsencrypt-staging` first. |
| `kubectl` timeout from laptop | Port 6443 blocked, or kubeconfig still points at `127.0.0.1`, or missing `--tls-san`. |
| HPA shows `<unknown>` | metrics-server not ready or pods lack `resources.requests`. |
| Node `NotReady` | SSH to it (§4.6): `systemctl status k3s-agent`, `journalctl -u k3s-agent -n 100`, then check the firewall (8472/udp, 10250/tcp) and disk (`df -h`). |
| Pod stuck `ContainerCreating` | `describe pod` Events first. Then on its node: `sudo k3s crictl images` (is the image pulled?), `journalctl -u k3s-agent`, `df -h`. |
| Secret missing / `CreateContainerConfigError` | The Secret wasn't created before the app. Run the `kubectl create secret` command from §7.1, then `kubectl -n crud rollout restart deployment/crud-app`. |

### Cheat-sheet: cleanup
```bash
helm -n crud uninstall crud-app          # if you used the chart (§10); keeps the Mongo volume and your Secret
kubectl delete namespace crud            # removes everything in it (PVCs too, and the TLS Secret)
helm -n cert-manager uninstall cert-manager   # if you installed cert-manager
# uninstall k3s:  /usr/local/bin/k3s-uninstall.sh (master)  /usr/local/bin/k3s-agent-uninstall.sh (worker)
```

---

## 12. Next steps

- **Gateway features you now get for free:** weighted canaries, redirects, header rules and multiple apps behind one Gateway (§8.1). Add more `HTTPRoute`s on the same Gateway; use a `ReferenceGrant` to route to Services in other namespaces.
- **Wildcard / DNS-01 certificates:** HTTP-01 can't issue `*.example.com`; use a DNS-01 solver with your DNS provider's API.
- **Publish the chart:** `helm package helm/crud-app` and push it to an OCI registry (`helm push`), then `helm install` it from anywhere, or let **Argo CD / Flux** install it from Git (GitOps).
- **Helm for the infrastructure too:** cert-manager already comes from a chart (§7.6). Traefik's settings are a `HelmChartConfig`: the same idea.
- **Load balancer:** not needed on k3s. A DigitalOcean Load Balancer only adds a single stable IP and failover across nodes.
- **Mongo HA:** use a 3-replica replica set (or MongoDB Atlas: `--set mongo.enabled=false`) instead of a single pod.
- **Config hygiene:** move non-secret config to a `ConfigMap` (or chart values); never commit real secrets. Create them with `kubectl create secret` (§7.1) or encrypt them with sealed-secrets/SOPS.
- **CI/CD:** GitHub Actions → build & push image → `helm upgrade --install --atomic --set image.tag=$GITHUB_SHA`.
- **Costs:** destroy droplets when finished. DigitalOcean bills while they exist.

---

## 13. What was tested while writing this guide

| Item | Status |
|---|---|
| **Kompose 1.37.0** run for real on the Compose files shown in §6 (the output in §6.4 and the behaviours in §6.3's table are what it actually produced) | ✅ ran |
| **Helm chart:** `helm lint --strict`, and `helm template` for `ingress`, `gateway`, `gateway` + redirect, TLS off, autoscaling off, Mongo off, and the `required` check for `existingSecret` | ✅ ran, with Helm **3.10.1** (I could not download Helm's official release here; I used a binary from an unofficial npm package, only for linting and rendering, in an empty environment without network) |
| The chart's rendered Deployment, StatefulSet, HPA and Ingress compared with the plain YAML of §7: identical except an explicit `imagePullPolicy` | ✅ ran |
| All `k8s/**/*.yaml` and every rendered chart variant checked with `kubeconform` (Namespace, Service, StatefulSet, Deployment, HPA, Ingress, Pod are schema-validated; Gateway, HTTPRoute, ClusterIssuer and HelmChartConfig are custom resources with no schema there, so only their YAML syntax was checked) | ✅ ran (partly) |
| The Node.js app code of §1 | ⚠️ **not re-run** in this update: unchanged from the version you attached |
| **A real k3s cluster:** Traefik's Ingress and Gateway providers **running side by side**, the 8000/8443 ports, cert-manager issuing certificates through the Ingress solver and the Gateway solver, the cut-over in §9 (including whether the existing `crud-tls` Secret is reused or reissued), `helm install/upgrade/rollback/test`, and moving the Mongo StatefulSet from plain YAML to Helm | ⚠️ **not run.** These steps follow the k3s, Traefik, cert-manager, Gateway API and Helm documentation and Kubernetes' documented behaviour. The check commands in each section let you confirm every step on your cluster |
| `docker build`, Docker Hub, DigitalOcean, Let's Encrypt | ⚠️ **not run** |