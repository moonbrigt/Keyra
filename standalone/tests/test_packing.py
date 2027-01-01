"""Alias optimization must retain public names and reject ambiguous scopes."""
import importlib.util
from pathlib import Path
from unittest import TestCase

spec=importlib.util.spec_from_file_location('packing_under_test',Path(__file__).parents[1]/'pack_board.py')
packing=importlib.util.module_from_spec(spec);spec.loader.exec_module(packing)

class PackingTests(TestCase):
    def test_local_alias_keeps_arguments_attributes_keywords_and_unicode_offsets(self):
        source='''
def sample(value, *, factor=2):
    existing = value + factor
    label = "中文"; result = existing * 3
    return dict(result=result, label=label)
'''
        packed=packing.compact_locals(source)
        self.assertLess(len(packed),len(source))
        a={};b={};exec(source,a);exec(packed,b)
        for value in (-5,0,17):self.assertEqual(a['sample'](value=value,factor=5),b['sample'](value=value,factor=5))

    def test_reflection_closures_and_comprehensions_are_not_renamed(self):
        for source in (
            'def f():\n    label=4\n    return locals()["label"]\n',
            'def f():\n    label=4\n    return [label for label in range(label)]\n',
            'def f():\n    label=4\n    return lambda: label\n',
            'def f():\n    global label\n    label=4\n    return label\n'):
            self.assertEqual(packing.compact_locals(source),source)

    def test_existing_local_and_global_names_cannot_collide(self):
        source='a=7\ndef f(b):\n    longer=a+b\n    other=longer*2\n    return longer+other\n'
        a={};b={};exec(source,a);exec(packing.compact_locals(source),b)
        self.assertEqual(a['f'](9),b['f'](9))

    def test_exception_binding_is_reserved_even_when_it_is_never_read(self):
        source='def f():\n    try:\n        raise ValueError()\n    except ValueError as a:\n        result=7\n    return result\n'
        a={};b={};exec(source,a);exec(packing.compact_locals(source),b)
        self.assertEqual(a['f'](),b['f']())

    def test_short_names_imports_and_comprehension_scopes_stay_distinct(self):
        text="""def f(n):
    import math as a
    aa=n+4
    data=[aa+x for x in range(n)]
    selected=[aa*2 for aa in data]
    return aa,selected,a.isfinite(aa)
"""
        a={};b={}
        exec(text,a);exec(packing.compact_locals(text),b)
        for i in range(10):self.assertEqual(a['f'](i),b['f'](i))

    def test_clocks_leave_literals_and_local_bindings_alone(self):
        text='import time\ndef f():\n    return ("time.ticks_ms()",'+('time.ticks_ms(),'*10)+')\n'
        result=packing.compact_ticks(text)
        self.assertLess(len(result),len(text))
        a={};exec(result,a)
        from types import SimpleNamespace
        for n in (5,-1,160):
            a['time']=SimpleNamespace(ticks_ms=lambda:n)
            self.assertEqual(('time.ticks_ms()',)+(n,)*10,a['f']())
        for changed in (text.replace('f()','f(time)'),text+'def _t():return False\n'):
            self.assertEqual(changed,packing.compact_ticks(changed))

    def test_trim_continuations_preserves_literals_and_precedence(self):
        source='def f(x):\n    return ("#1",  # ignored\n        (x and\n         True), x +\n        3)\n'
        a={};b={};exec(source,a);exec(packing.trim_continuations(source),b)
        self.assertEqual(a['f'](2),b['f'](2))
