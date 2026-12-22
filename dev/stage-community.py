"""Produce a reviewable patch from the stopped instances' configs. Does not write to instances."""
import difflib
import pathlib
import sys
import yaml

def transform(path,source):
    if 'DeluxeHub' in path:
        music = '    jukebox:\n      material: JUKEBOX\n      amount: 1\n      slot: 1\n'
        assert source.count(music)==1
        result=source.replace(music,'''    account:
      material: PLAYER_HEAD
      username: "%player_name%"
      amount: 1
      slot: 1
      display_name: "&r&a个人档案 &7（右键点击）"
      lore:
        - '&r&7右键点击查看角色信息、好友与公会。'
      actions:
        - "[COMMAND] cct"
'''+music.replace('slot: 1','slot: 2'))
        items=yaml.safe_load(result)['custom_join_items']['items']
        assert len(set(i['slot'] for i in items.values()))==len(items)
    else:
        old='&6&l会员特权<br>&r&f&l右键查看与开通会员'
        assert source.count(old)==source.count('command: cct vip\n')==1
        result=source.replace(old,'&6&l点券商店<br>&r&f&l右键打开商店').replace('command: cct vip\n','command: cct store\n')
        yaml.safe_load(result)
    return ''.join(difflib.unified_diff(source.splitlines(True),result.splitlines(True),'a/'+path,'b/'+path,n=1))

for path in ['Lobby2/plugins/DeluxeHub/config.yml','Lobby2/plugins/Citizens/saves.yml','Survival2/plugins/Citizens/saves.yml']:
    print(transform(path,(pathlib.Path(sys.argv[1])/path).read_text()),end='')
