# Kloudlite SDK for Python

```sh
pip install kloudlite-sdk
```

```python
from kloudlite import Kloudlite

kl = Kloudlite()  # uses the credentials of `kloudlite login`
```

A snapshot push is a storage commit; a tag names one and moves only when asked:

```python
kl.workspaces.take_snapshot(workspace="api", tag="wip-auth", labels=["auth"])
kl.volumes.list(label="auth")
kl.volumes.describe(owner="acme", name="api-home", description="API dev home")
kl.volumes.set_tag(owner="acme", name="api-home", tag="base", version=4)
kl.volumes.delete_tag(owner="acme", name="api-home", tag="wip-auth")
```

Tool boxes run one engine (`forma`, 3D modeling) in a VM of their own. Actions go through the box's door:

```python
tb = kl.tool_boxes
tb.create(box="acme/cad", kind="forma")
r = tb.eval(box="acme/cad", code="cube(10)", out=["part.png"])  # r["images"][0]["png"] is base64
tb.export(box="acme/cad", path="out/part.step")
data = tb.download(box="acme/cad", path="out/part.step")  # bytes
url = tb.embed_url(box="acme/cad", ttl_secs=600)  # put it in an <iframe>
```

A refusal is an `ApiError` with `status`, `code` and `hint` (the server's, else a built-in one):

```python
from kloudlite import ApiError

try:
    tb.start(box="acme/cad")
except ApiError as e:
    print(e.status, e.code, e.hint)  # 409 RUNNING_LIMIT stop another running box first, ...
```

The distribution is `kloudlite-sdk`; the import name is `kloudlite`. The PyPI project named `kloudlite` is a different package.
