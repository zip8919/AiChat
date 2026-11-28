#!/usr/bin/env python3
"""通过 GitHub REST API 提交（本地 git 连不上 github.com，全程走 HTTPS API）。

本地 HEAD 就是上一个已发布的提交，用它做 base_tree；改动按文件逐个上传 blob，
组一棵新树，再建提交、移动分支指针。
"""
import base64
import json
import os
import subprocess
import sys
import urllib.request

OWNER = "zip8919"
REPO = "AiChat"
BRANCH = "master"
TOKEN = os.environ.get("GH_TOKEN") or sys.exit("需要 GH_TOKEN")
API = "https://api.github.com"


def call(method, path, payload=None):
    url = API + path
    data = None if payload is None else json.dumps(payload).encode()
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Authorization", "Bearer " + TOKEN)
    req.add_header("Accept", "application/vnd.github+json")
    if data:
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return json.loads(r.read().decode() or "{}")
    except urllib.error.HTTPError as e:
        sys.exit("%s %s -> %s: %s" % (method, path, e.code, e.read().decode()[:800]))


def changed_files():
    out = subprocess.check_output(
        ["git", "status", "--porcelain", "-uall"], text=True)
    files = []
    deleted = []
    for line in out.splitlines():
        st, path = line[:2], line[3:].strip()
        if st.strip() == "D":
            deleted.append(path)
        else:
            files.append(path)
    return files, deleted


def main():
    head = subprocess.check_output(
        ["git", "rev-parse", "HEAD"], text=True).strip()
    local = subprocess.check_output(
        ["git", "rev-parse", BRANCH], text=True).strip()
    if head != local:
        sys.exit("本地 HEAD 与 %s 不一致，先确认工作区" % BRANCH)

    ref = call("GET", "/repos/%s/%s/git/ref/heads/%s" % (OWNER, REPO, BRANCH))
    remote_sha = ref["object"]["sha"]
    # 以远端作为父提交：本地 git 只是工作区镜像，它的历史与远端未必一一对应
    base_tree = call("GET", "/repos/%s/%s/git/commits/%s" % (OWNER, REPO, remote_sha))["tree"]["sha"]
    print("remote", remote_sha[:10], "local", head[:10])

    files, deleted = changed_files()
    if not files and not deleted:
        sys.exit("没有改动")

    tree = []
    for path in files:
        with open(path, "rb") as f:
            content = f.read()
        blob = call("POST", "/repos/%s/%s/git/blobs" % (OWNER, REPO), {
            "content": base64.b64encode(content).decode(),
            "encoding": "base64",
        })
        tree.append({"path": path, "mode": "100755" if os.access(path, os.X_OK) else "100644",
                     "type": "blob", "sha": blob["sha"]})
        print("blob", path, blob["sha"][:10])
    for path in deleted:
        tree.append({"path": path, "mode": "100644", "type": "blob", "sha": None})
        print("delete", path)

    new_tree = call("POST", "/repos/%s/%s/git/trees" % (OWNER, REPO),
                    {"base_tree": base_tree, "tree": tree})

    message = sys.argv[1] if len(sys.argv) > 1 else "update"
    commit = call("POST", "/repos/%s/%s/git/commits" % (OWNER, REPO), {
        "message": message,
        "tree": new_tree["sha"],
        "parents": [remote_sha],
    })
    call("PATCH", "/repos/%s/%s/git/refs/heads/%s" % (OWNER, REPO, BRANCH),
         {"sha": commit["sha"], "force": False})
    print("commit", commit["sha"])
    print("url", commit["html_url"])


if __name__ == "__main__":
    main()
