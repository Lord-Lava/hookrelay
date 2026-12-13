"""Runs the verification cases against samples/python/verify.py, or with --section9 FILE against the
Python example that scripts/run-samples.ts extracted from docs/receiving-webhooks.md section 9. The
case's clock is passed as the example's `now` parameter, and its module-level `time` is replaced by a
clock that fails, so the example cannot fall back to the system clock."""
import base64
import importlib.util
import sys
import types


def load_cases(path):
    cases = []
    with open(path, encoding='utf-8') as handle:
        for line in handle.read().strip().split('\n'):
            name, secret, msg_id, timestamp, body, header, now, expected = line.split('\t')
            cases.append((name, secret, msg_id, timestamp, base64.b64decode(body), header, int(now), expected == 'true'))
    return cases


def main(argv):
    cases_file, mode, path = argv[1], argv[2], argv[3]
    if mode == '--section9':
        namespace = {}
        with open(path, encoding='utf-8') as handle:
            exec(compile(handle.read(), path, 'exec'), namespace)

        def no_clock():
            raise AssertionError('the section 9 example read the system clock instead of its now parameter')
        namespace['time'] = types.SimpleNamespace(time=no_clock)

        def verify_case(case):
            return namespace['verify'](case[1], case[2], case[3], case[4], case[5], now=case[6])
    else:
        spec = importlib.util.spec_from_file_location('verify', path)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)

        def verify_case(case):
            return module.verify(case[1], case[2], case[3], case[4], case[5], now=case[6])
    failures = 0
    for case in load_cases(cases_file):
        actual = verify_case(case)
        passed = actual is case[7]
        failures += 0 if passed else 1
        print(f"{'PASS' if passed else 'FAIL'} {case[0]}" + ('' if passed else f' (expected {case[7]}, got {actual})'))
    return 0 if failures == 0 else 1


if __name__ == '__main__':
    sys.exit(main(sys.argv))
