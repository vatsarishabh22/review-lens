#!/bin/bash
# The Linux half of WslTest: a user of its own with git, gh, an ssh alias and a repository with a worktree. Every login is made up.
set -euxo pipefail
apt-get update -q && apt-get install -yq git gh openssh-client
useradd -m -s /bin/bash dev
printf '[user]\ndefault=dev\n' > /etc/wsl.conf
# a glab that knows one made-up token; Windows has none
printf '#!/bin/sh\necho glpat-made-up-linux\n' > /usr/local/bin/glab; chmod +x /usr/local/bin/glab
sudo -iu dev bash -eux <<'DEV'
echo 'export RL_FROM=linux-profile' >> ~/.profile
mkdir -p ~/.config/gh ~/.ssh
printf 'github.com:\n    users:\n        linux-user:\n    user: linux-user\n' > ~/.config/gh/hosts.yml
echo 'version: "1"' > ~/.config/gh/config.yml # else gh tries to migrate the made-up account and stops
printf 'Host work\n    HostName linux.example\n' > ~/.ssh/config; chmod 600 ~/.ssh/config
git config --global user.name t; git config --global user.email t@example.com
mkdir ~/shop && cd ~/shop && git init -qb main
echo one > a.py; git add .; git commit -qm base
git checkout -qb feat; echo two > a.py; git commit -qam change; git checkout -q main
git worktree add -q ~/tree -b tree
echo mine > mine.txt
DEV
