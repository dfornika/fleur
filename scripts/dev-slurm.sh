#!/usr/bin/env bash
#
# dev-slurm.sh - a throwaway single-node SLURM "cluster" for developing and
# testing Fleur's SLURM executor (Ubuntu/Debian, run as root, e.g. in a dev
# container). Not for production.
#
#   scripts/dev-slurm.sh install   # apt-get install slurm-wlm munge (+ apptainer, optional)
#   scripts/dev-slurm.sh start     # write config, start munged, slurmctld, slurmd
#   scripts/dev-slurm.sh status    # sinfo + squeue
#   scripts/dev-slurm.sh stop      # stop the daemons
#
# The node is "localhost" with all of this machine's CPUs and (most of) its
# memory; no cgroups (ProctrackType=proctrack/linuxproc, TaskPlugin=task/none),
# no accounting daemon (sacct fails; Fleur falls back to `scontrol show job`).
# Memory is enforced only by SLURM's polling (JobAcctGatherType
# jobacct_gather/linux), so OUT_OF_MEMORY kills are approximate here.
set -euo pipefail

conf_dir=/etc/slurm
state_dir=/var/spool/slurmctld
spool_dir=/var/spool/slurmd
log_dir=/var/log/slurm

install() {
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq
  apt-get install -y -qq slurm-wlm munge
  if [[ "${WITH_APPTAINER:-1}" == 1 ]] && ! command -v apptainer >/dev/null; then
    apt-get install -y -qq apptainer || {
      apt-get install -y -qq software-properties-common
      add-apt-repository -y ppa:apptainer/ppa
      apt-get update -qq
      apt-get install -y -qq apptainer
    }
  fi
}

write_config() {
  local cpus mem
  cpus=$(nproc)
  # leave ~1 GiB for the OS
  mem=$(( $(awk '/MemTotal/ {print int($2/1024)}' /proc/meminfo) - 1024 ))
  mkdir -p "$conf_dir" "$state_dir" "$spool_dir" "$log_dir"
  cat > "$conf_dir/slurm.conf" <<EOF
ClusterName=fleurdev
SlurmctldHost=localhost
SlurmUser=root
SlurmdUser=root
AuthType=auth/munge
StateSaveLocation=$state_dir
SlurmdSpoolDir=$spool_dir
SlurmctldPidFile=/run/slurmctld.pid
SlurmdPidFile=/run/slurmd.pid
SlurmctldLogFile=$log_dir/slurmctld.log
SlurmdLogFile=$log_dir/slurmd.log
ProctrackType=proctrack/linuxproc
TaskPlugin=task/none
SelectType=select/cons_tres
SelectTypeParameters=CR_Core_Memory
JobAcctGatherType=jobacct_gather/linux
JobAcctGatherFrequency=5
# without cgroups, enforce --mem by polling (so OUT_OF_MEMORY can be tested)
JobAcctGatherParams=OverMemoryKill
AccountingStorageType=accounting_storage/none
JobCompType=jobcomp/none
MpiDefault=none
ReturnToService=2
SchedulerType=sched/backfill
# on this toy cluster jobs are started by the backfill pass: run it often
SchedulerParameters=bf_interval=1
MinJobAge=300
KillWait=5
NodeName=localhost CPUs=$cpus RealMemory=$mem State=UNKNOWN
PartitionName=debug Nodes=localhost Default=YES MaxTime=INFINITE State=UP
PartitionName=bigmem Nodes=localhost MaxTime=INFINITE State=UP
EOF
  # no cgroup.conf: SLURM 23.11 has no "disabled" cgroup plugin, and without
  # the file slurmd (with proctrack/linuxproc, task/none) never loads one
  rm -f "$conf_dir/cgroup.conf"
}

start() {
  write_config
  if [[ ! -s /etc/munge/munge.key ]]; then
    mkdir -p /etc/munge
    dd if=/dev/urandom bs=1 count=1024 of=/etc/munge/munge.key 2>/dev/null
  fi
  chown munge:munge /etc/munge/munge.key 2>/dev/null || true
  chmod 400 /etc/munge/munge.key
  mkdir -p /run/munge /var/log/munge /var/lib/munge
  chown munge:munge /run/munge /var/log/munge /var/lib/munge 2>/dev/null || true
  pgrep -x munged >/dev/null || su -s /bin/sh munge -c munged 2>/dev/null || munged --force
  pgrep -x slurmctld >/dev/null || slurmctld
  sleep 1
  pgrep -x slurmd >/dev/null || slurmd
  for _ in $(seq 1 30); do
    if sinfo -h -o '%T' 2>/dev/null | grep -qE '^(idle|mixed|allocated)'; then
      echo "slurm is up:"; sinfo; return 0
    fi
    scontrol update nodename=localhost state=resume >/dev/null 2>&1 || true
    sleep 1
  done
  echo "slurm did not come up; see $log_dir/*.log" >&2
  sinfo >&2 || true
  return 1
}

stop() {
  pkill -x slurmd || true
  pkill -x slurmctld || true
  pkill -x munged || true
}

case "${1:-start}" in
  install) install ;;
  start)   start ;;
  stop)    stop ;;
  status)  sinfo; squeue ;;
  *) echo "usage: $0 {install|start|stop|status}" >&2; exit 2 ;;
esac
