"""Run privately on the archive owner's computer with an authenticated GitHub CLI."""
import argparse
import base64
import subprocess
import zipfile

REPOSITORY = "ereeeer/qingi"


def main():
    parser = argparse.ArgumentParser(description="仅把旧版签名写入轻译仓库的 GitHub Actions Secrets")
    parser.add_argument("archive", help="旧版源码 zip 的本机路径")
    args = parser.parse_args()
    with zipfile.ZipFile(args.archive) as archive:
        p12 = archive.read("signing/qingyi.p12")
        lines = archive.read("signing/signing.properties").splitlines()
    password = next(line.partition(b"=")[2] for line in lines if line.startswith(b"storePassword="))
    if not password or not p12:
        raise SystemExit("未找到完整的签名配置")
    for name, data in [
        ("QINGYI_STORE_PASSWORD", password),
        ("QINGYI_P12_BASE64", base64.b64encode(p12)),
    ]:
        subprocess.run(["gh", "secret", "set", name, "--repo", REPOSITORY],
                       input=data, check=True)
    print("两项 Actions Secrets 已更新。请重新运行分支上的工作流。")


if __name__ == "__main__":
    main()
