"""The server for the tests: every module of server/tubehaus behind one object.

    ts = load()
    ts.eng_search(...)            # whichever module has it
    ts.jsave = lambda *a: None    # replaced for every module that uses it
"""
import importlib
import importlib.util
import pathlib
import sys
import types

SERVER = pathlib.Path(__file__).resolve().parent.parent / "server"


class Server(types.ModuleType):
    """a name read here comes from the module that defines it, and one set here is set in each module that uses it"""

    def __init__(self, name, modules):
        super().__init__(name)
        where = {}
        for m in modules:
            for k in vars(m):
                if not (k.startswith("__") and k.endswith("__")):
                    where.setdefault(k, []).append(m)
        self.__dict__.update(_modules=modules, _where=where)

    def _home(self, k):
        """the module that defines k: functions and classes say so themselves, else the first that has it"""
        ms = self.__dict__["_where"].get(k)
        if not ms:
            raise AttributeError(f"no module of the server has {k!r}")
        return ms

    def __getattr__(self, k):
        if k.startswith("__"):
            raise AttributeError(k)
        for m in self._home(k):
            if k in vars(m):
                return vars(m)[k]
        raise AttributeError(k)

    def __setattr__(self, k, v):
        for m in self._home(k):
            setattr(m, k, v)

    def __delattr__(self, k):          # (mock.patch takes its own away before it puts the old one back)
        for m in self._home(k):
            vars(m).pop(k, None)


def load(name="tubehaus"):
    """the server's modules, read anew under this package name (another name: a second server, apart from the first)"""
    spec = importlib.util.spec_from_file_location(name, SERVER / "tubehaus" / "__init__.py",
                                                  submodule_search_locations=[str(SERVER / "tubehaus")])
    sys.modules[name] = package = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(package)
    app = importlib.import_module(name + ".app")
    return Server(name, [importlib.import_module(f"{name}.{m}") for m in app.MODULES])
