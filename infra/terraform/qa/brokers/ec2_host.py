"""Explicit Linux EC2 volume and broker startup. Never initializes a block device."""
import argparse
import ipaddress
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import tempfile
from uuid import UUID

from cold_shutdown import KAFKA_STOP_SECONDS, RABBIT_STOP_SECONDS
import render

DATA_ROOT = Path('/var/lib/uio-messaging')
RUN_ROOT = Path('/run/uio-messaging')
LAYOUT = {
    'kafka': (1000, 1000, '/var/lib/kafka/data', (9093, 9094, 9095), KAFKA_STOP_SECONDS),
    'rabbitmq': (100, 101, '/var/lib/rabbitmq', (5671, 4369, 25672), RABBIT_STOP_SECONDS),
}
PRIVATE_NETWORKS = tuple(map(ipaddress.ip_network, ('10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16')))


def hostname(broker, index):
    return f'{broker}-{index}.messaging.qa.internal'


def config_files(broker, index):
    scripts = {f'{name}.sh': (render.HERE / f'{broker}-{name}.sh').read_text(encoding='ascii')
               for name in ('start', 'bootstrap')}
    if broker == 'kafka':
        return scripts | {
            'prepare.sh': (render.HERE / 'kafka-prepare.sh').read_text(encoding='ascii'),
            'server.properties': render.kafka_config(index, hostname),
        }
    return scripts | {
        'rabbitmq.conf': render.rabbit_config(hostname),
        'inter-node.config': render.peer_config(),
        'enabled_plugins': '[rabbitmq_auth_mechanism_ssl].\n',
        'definitions.json': json.dumps(render.definitions()) + '\n',
    }


def runtime_flags(broker, index, cluster_id):
    uid, gid, _, _, timeout = LAYOUT[broker]
    flags = [
        '--hostname', hostname(broker, index), '--user', f'{uid}:{gid}', '--read-only',
        '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges', '--stop-timeout', str(timeout),
        '--tmpfs', '/tmp:rw,nodev,nosuid,size=33554432,mode=1777',
        '--tmpfs', f'/run/uio-broker:rw,nodev,nosuid,noexec,size=8388608,uid={uid},gid={gid},mode=0700',
    ]
    env = {'UIO_BROKER_EC2_DNS': '1'}
    if broker == 'kafka':
        env.update(CLUSTER_ID=cluster_id, NODE_ID=str(index), KAFKA_HEAP_OPTS='-Xms256m -Xmx384m')
    else:
        peer = '-proto_dist inet_tls -ssl_dist_optfile /etc/uio/inter-node.config +S 2:2'
        env.update(RABBITMQ_NODENAME=f'rabbit@{hostname(broker, index)}', RABBITMQ_USE_LONGNAME='true',
                   RABBITMQ_CONFIG_FILE='/etc/uio/rabbitmq.conf',
                   RABBITMQ_ENABLED_PLUGINS_FILE='/etc/uio/enabled_plugins',
                   RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS=peer, RABBITMQ_CTL_ERL_ARGS=peer)
    for key, value in env.items():
        flags.extend(('-e', f'{key}={value}'))
    return flags


def entrypoint(broker):
    shell = '/bin/bash' if broker == 'kafka' else '/bin/sh'
    return ['--entrypoint', shell, render.IMAGES[broker], '/etc/uio/start.sh']


def validate(manifest):
    fields = {'member', 'volume_id', 'filesystem_uuid', 'filesystem', 'private_ip', 'cluster_id'}
    if not isinstance(manifest, dict) or set(manifest) != fields:
        raise ValueError('Expected the six documented broker manifest fields')
    member, volume, filesystem_uuid, filesystem, address, cluster = (
        manifest[key] for key in ('member', 'volume_id', 'filesystem_uuid', 'filesystem', 'private_ip', 'cluster_id'))
    if not all(isinstance(value, str) for value in (member, volume, filesystem_uuid, filesystem, address)):
        raise ValueError('Broker member, volume, filesystem and address must be strings')
    if not re.fullmatch(r'(kafka|rabbitmq)-[0-2]', member) or not re.fullmatch(r'vol-[0-9a-f]{17}', volume):
        raise ValueError('Invalid member or EBS volume ID')
    if filesystem not in ('ext4', 'xfs') or filesystem_uuid != str(UUID(filesystem_uuid)):
        raise ValueError('Require the canonical UUID of a preformatted ext4 or XFS volume')
    if not any(ipaddress.IPv4Address(address) in net for net in PRIVATE_NETWORKS):
        raise ValueError('The listener address must be private IPv4')
    broker, index = member.split('-')
    if broker == 'kafka':
        if not isinstance(cluster, str) or not re.fullmatch(r'[A-Za-z0-9_-]{22}', cluster):
            raise ValueError('Kafka requires its stable KRaft cluster ID')
    elif cluster is not None:
        raise ValueError('RabbitMQ cluster_id must be null')
    return broker, int(index)


def command(*args):
    return subprocess.run(args, check=True, text=True, capture_output=True, timeout=60).stdout


def checked_path(path, kind, owner=0, group=None, forbidden_mode=0o022):
    info = path.lstat()
    if (not kind(info.st_mode) or info.st_uid != owner or
            (group is not None and info.st_gid != group) or info.st_mode & forbidden_mode):
        raise ValueError(f'Unsafe path ownership, type or permissions: {path}')
    return info


def disk_for(manifest, run):
    disks = json.loads(run('lsblk', '--json', '--paths', '--nodeps', '--output',
                           'NAME,TYPE,SERIAL,FSTYPE,UUID,MOUNTPOINTS'))['blockdevices']
    expected = manifest['volume_id'].replace('-', '')
    matches = [disk for disk in disks if (disk.get('serial') or '').replace('-', '') == expected]
    if len(matches) != 1:
        raise ValueError('Expected exactly one block device with the declared EBS serial')
    disk = matches[0]
    if (disk['type'] != 'disk' or not re.fullmatch(r'/dev/nvme\d+n\d+', disk['name'])
            or disk['fstype'] != manifest['filesystem'] or disk['uuid'] != manifest['filesystem_uuid']):
        raise ValueError('EBS device type, filesystem or UUID mismatch')
    return disk['name'], {path for path in (disk.get('mountpoints') or []) if path}


def mount_table(run):
    return json.loads(run('findmnt', '--json', '--list', '--output',
                          'SOURCE,FSTYPE,OPTIONS,TARGET'))['filesystems']


def mount_data(manifest, run=command):
    broker, _ = validate(manifest)
    root = DATA_ROOT / manifest['member']
    checked_path(DATA_ROOT.parent, stat.S_ISDIR)
    DATA_ROOT.mkdir(mode=0o755, exist_ok=True)
    checked_path(DATA_ROOT, stat.S_ISDIR)
    root.mkdir(mode=0o755, exist_ok=True)
    checked_path(root, stat.S_ISDIR)
    device, mounts = disk_for(manifest, run)
    if mounts != {str(root)}:
        # A foreign mount (including a bind mount) or underlying files must never be covered.
        if mounts or any(record['target'] == str(root) for record in mount_table(run)) or any(root.iterdir()):
            raise ValueError('EBS volume or intended mount point is already in use')
        run('mount', '-t', manifest['filesystem'], '-o', 'rw,nodev,nosuid,noexec', '--', device, str(root))
    current_device, current_mounts = disk_for(manifest, run)
    records = mount_table(run)
    mounted = [record for record in records if record['target'] == str(root)]
    if (current_device != device or current_mounts != {str(root)} or len(mounted) != 1
            or mounted[0]['source'] != device
            or mounted[0]['fstype'] != manifest['filesystem']
            or not {'rw', 'nodev', 'nosuid', 'noexec'} <= set(mounted[0]['options'].split(','))):
        raise ValueError('Mounted filesystem source or safety options did not match')
    checked_path(root, stat.S_ISDIR)
    marker = root / '.uio-broker.json'
    checked_path(marker, stat.S_ISREG)
    identity = {key: manifest[key] for key in ('member', 'volume_id', 'filesystem_uuid', 'cluster_id')}
    if json.loads(marker.read_text(encoding='ascii')) != identity:
        raise ValueError('Mounted disk identity is not approved for this broker member')
    data = root / 'data'
    uid, gid, *_ = LAYOUT[broker]
    checked_path(data, stat.S_ISDIR, uid, gid)
    if (data.stat().st_dev != root.stat().st_dev
            or any(Path(record['target']).is_relative_to(data) for record in records)):
        raise ValueError('Broker data must live directly on the verified EBS filesystem')
    return data


def staged_private(member, broker, run):
    private = RUN_ROOT / member / 'private'
    checked_path(RUN_ROOT.parent, stat.S_ISDIR)
    checked_path(RUN_ROOT, stat.S_ISDIR)
    checked_path(private.parent, stat.S_ISDIR)
    _, gid, *_ = LAYOUT[broker]
    staging = checked_path(private, stat.S_ISDIR, group=gid, forbidden_mode=0o027)
    if run('findmnt', '-n', '-o', 'FSTYPE', '--target', str(private)).strip() != 'tmpfs':
        raise ValueError('Private material must be staged in tmpfs')
    files = render.KAFKA_FILES if broker == 'kafka' else render.RABBIT_FILES
    if {path.name for path in private.iterdir()} != set(files.values()):
        raise ValueError('Staged files must match the exact broker manifest')
    for filename in files.values():
        info = checked_path(private / filename, stat.S_ISREG, group=gid, forbidden_mode=0o137)
        if info.st_dev != staging.st_dev or not info.st_size or not info.st_mode & 0o040:
            raise ValueError('Private material must be nonempty and group-readable on the same tmpfs')
    return private


def verify_network(address, run):
    links = json.loads(run('ip', '-j', '-4', 'addr', 'show', 'scope', 'global', 'up'))
    if not any(info.get('local') == address for link in links for info in link['addr_info']):
        raise ValueError('The declared private IPv4 is not assigned to an active local interface')
    # IPv6 IMDS is disabled in brokers.tf. Require the Docker IPv4 bridge guard too.
    forward = run('iptables', '-S', 'FORWARD').splitlines()
    if next((rule for rule in forward if rule.startswith('-A FORWARD ')), '') != '-A FORWARD -j DOCKER-USER':
        raise ValueError('Docker metadata protection must run first in the FORWARD chain')
    rules = run('iptables', '-S', 'DOCKER-USER').splitlines()
    first = next((rule for rule in rules if rule.startswith('-A DOCKER-USER ')), '')
    actions = ('DROP', 'REJECT', 'REJECT --reject-with icmp-port-unreachable')
    if first not in {f'-A DOCKER-USER -d 169.254.169.254/32 -j {action}' for action in actions}:
        raise ValueError('Docker must block instance metadata before processing other user rules')


def docker_args(manifest, config, private, data):
    broker, index = validate(manifest)
    _, _, destination, ports, _ = LAYOUT[broker]
    args = ['docker', 'run', '--detach', '--pull=never', '--restart=no', '--network', 'bridge',
            '--name', f"uio-qa-{manifest['member']}", *runtime_flags(broker, index, manifest['cluster_id'])]
    for port in ports:
        args.extend(('--publish', f"{manifest['private_ip']}:{port}:{port}"))
    for source, target, mode in ((config, '/etc/uio', ',readonly'), (config, '/etc/uio-bootstrap', ',readonly'),
                                 (private, '/run/uio-private', ',readonly'), (data, destination, '')):
        args.extend(('--mount', f'type=bind,src={source},dst={target},bind-recursive=disabled{mode}'))
    return [*args, *entrypoint(broker)]


def start(manifest, run=command):
    broker, index = validate(manifest)
    verify_network(manifest['private_ip'], run)
    private = staged_private(manifest['member'], broker, run)
    data = mount_data(manifest, run)
    # Keep the config bind source for this container's lifetime, even if Docker
    # returns an error after creating it. All generated config is nonsecret.
    config = Path(tempfile.mkdtemp(prefix='config-', dir=RUN_ROOT / manifest['member']))
    for filename, contents in config_files(broker, index).items():
        path = config / filename
        path.write_text(contents, encoding='ascii', newline='\n')
        path.chmod(0o444)
    config.chmod(0o755)
    return run(*docker_args(manifest, config, private, data)).strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('mount', 'start'))
    parser.add_argument('manifest', type=Path)
    args = parser.parse_args()
    if os.name != 'posix' or os.geteuid() != 0:
        parser.error('Run explicitly as root on the Linux broker host')
    try:
        checked_path(args.manifest, stat.S_ISREG)
        manifest = json.loads(args.manifest.read_text(encoding='ascii'))
        print(mount_data(manifest) if args.action == 'mount' else start(manifest))
    except subprocess.CalledProcessError as error:
        parser.exit(1, f'{error.cmd[0]} failed (exit {error.returncode})\n')
    except (OSError, ValueError, subprocess.TimeoutExpired) as error:
        parser.exit(1, f'{error}\n')


if __name__ == '__main__':
    main()
