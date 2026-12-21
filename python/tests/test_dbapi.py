import adbc_driver_manager as adbc
import pytest

from hugr_acl import dbapi


def test_options(monkeypatch):
    seen = {}
    monkeypatch.setattr(dbapi._dbapi, "connect", lambda **kwargs: seen.update(kwargs))
    dbapi.connect("grpc+tls://node:1", flow="native", username="ann", issuer=None, options={"adbc.x": "y"})
    assert seen["db_kwargs"] == {"uri": "grpc+tls://node:1", "acl.flow": "native", "username": "ann", "adbc.x": "y"}
    assert seen["autocommit"] is False and "driver" in seen


def test_the_module_is_pep_249():
    assert dbapi.apilevel == "2.0" and dbapi.paramstyle == "qmark" and dbapi.threadsafety == 1
    assert issubclass(dbapi.ProgrammingError, dbapi.Error) and dbapi.Error is adbc.Error


def test_the_carried_driver_refuses_an_option_it_does_not_know():
    if dbapi.driver() == {"driver": "acl"}:
        pytest.skip("a checkout carries no driver")
    with pytest.raises(dbapi.Error, match="acl.typo"):
        dbapi.connect("grpc+tls://localhost:1", typo="x")
