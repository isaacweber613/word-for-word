#!/bin/bash
# Invoked by network.mjs in its own Linux network namespace.
set -eu
[[ $(readlink /proc/self/ns/net) != $(readlink /proc/1/ns/net) ]] || exit 1
ip link set lo mtu 1500 up
ethtool -K lo tso off gso off gro off >/dev/null
tc qdisc add dev lo root handle 1: prio bands 4
for i in 0 1; do
  for j in 0 1; do
    n=$((1+2*i+j))
    port=$((20000+i))
    side=dport
    if [ "$j" = 1 ]; then side=sport; fi
    tc filter add dev lo protocol ip parent 1: prio "$n" u32 match ip "$side" "$port" 0xffff flowid 1:$n
    tc qdisc add dev lo parent 1:$n handle ${n}0: netem delay 20ms
  done
done
exec node bench/network.mjs "$@"