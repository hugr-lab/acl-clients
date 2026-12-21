"""The ADBC library loads by its manifest's name and answers for itself, with no node: python adbc_library_check.py <library>"""
import os, sys, tempfile

import adbc_driver_manager
from adbc_driver_manager import dbapi

library = os.path.abspath(sys.argv[1]).replace("\\", "/")
with tempfile.TemporaryDirectory() as manifests:
    with open(os.path.join(manifests, "acl.toml"), "w") as f:
        f.write(f'manifest_version = 1\nname = "acl"\n[Driver]\nentrypoint = "AdbcDriverAclInit"\nshared = "{library}"\n')
    os.environ["ADBC_DRIVER_PATH"] = manifests
    for options, want in (({"uri": "grpc+tls://127.0.0.1:1", "acl.nonsense": "1"}, "acl.nonsense"),
                          ({"uri": "grpc+tls://127.0.0.1:1", "acl.token": "x"}, "127.0.0.1:1")):
        try:
            dbapi.connect(driver="acl", db_kwargs=options, autocommit=True).close()
        except adbc_driver_manager.Error as e:
            if want not in str(e):
                sys.exit(f"expected {want!r} in: {e}")
        else:
            sys.exit(f"no refusal of {options}")
print("the library loads by its name")
