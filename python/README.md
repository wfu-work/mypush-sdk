# mypush-sdk (Python)

Zero-dependency Python server SDK for [MyPush](https://github.com/wfu-work/mypush) self-hosted push notification center.

## Install

```bash
pip install "git+https://github.com/wfu-work/mypush-sdk.git#subdirectory=python"
```

## Quick Start

```python
from mypush import MyPushClient, Priority, PushTarget, verify_webhook_signature

cli = MyPushClient(
    server_url="https://push.example.com",
    app_id="app_xxxx",
    app_secret="mps_xxxx",
    max_retries=2,
    retry_base_delay=0.3,
)

resp = cli.push_to_alias("admin", "Build Complete", "All tests passed", priority=Priority.HIGH)
cli.push_template("nightly_ok", {"env": "prod"}, target=PushTarget(tags=["ops"]))
```

See the [repository README](https://github.com/wfu-work/mypush-sdk#python-sdk) for full documentation.
