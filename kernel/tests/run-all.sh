#!/usr/bin/env bash
# Full regression: build the platform layer and the Java kernel, then run every test that judges itself.
#   tests/run-all.sh            all of them
#   TESTS="fs uefi" tests/run-all.sh
# A test passes when it exits 0 and its last FAILURES line says 0; running out of time is a failure.
# Logs: out/test-logs/NAME.log. Not here: measurements (gc, lat, par, many, soak), run-tcp-tests.sh (needs sudo).
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
LOGS=out/test-logs; mkdir -p $LOGS
make -C platform -j"$(nproc)" > $LOGS/make.log 2>&1 || { echo "platform build failed, see $LOGS/make.log"; exit 1; }
java/build.sh > $LOGS/java.log 2>&1 || { echo "Java kernel build failed, see $LOGS/java.log"; exit 1; }
rm -f out/root-sb.ext4
# fs first: it makes the root image that usb and iommu boot
ALL="fs store-unit escape abuse store dns quota quota2 grant connect netcompat appcompat serverapps persist vol
  nvme nvme-boot uefi usb iommu mem disk-guard deploy ipv6 bigdata multicast balloon arbiter server spring-1 spring-4"
passed=0 failed=()
for t in ${TESTS:-$ALL}; do
  case $t in
    spring-*) cmd="tests/spring-run.sh ${t#spring-}" ;;
    quota2) cmd=tests/quota-test2.sh ;;
    store-unit) cmd=tests/store-unit.sh ;;
    *) cmd=tests/$t-test.sh ;;
  esac
  s=$SECONDS
  timeout ${TEST_TIMEOUT:-900} $cmd > $LOGS/$t.log 2>&1; rc=$?
  summary=$(tr -d '\r' < $LOGS/$t.log | grep -a '^FAILURES' | tail -1)
  bad=$(grep -ac '^ *FAIL ' $LOGS/$t.log)
  if [ $rc = 0 ] && [ "$bad" = 0 ] && { [ -z "$summary" ] || [ "$summary" = "FAILURES: 0" ]; }; then
    passed=$((passed + 1)); echo "PASS $t ($((SECONDS - s)) s) $summary"
  else
    failed+=($t); echo "FAIL $t ($((SECONDS - s)) s) rc=$rc $summary"; grep -a '^ *FAIL ' $LOGS/$t.log | head -3 | cut -c1-200
  fi
done
echo "passed $passed, failed ${#failed[@]}: ${failed[*]:-none}"
[ ${#failed[@]} = 0 ]
