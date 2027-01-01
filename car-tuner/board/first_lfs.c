/* Host-only image builder. Link against the same MicroPython lib/littlefs as
 * the checked-in ESP32_GENERIC_C3 port. No C code or compiler runs in the car.
 * The working directory is a fresh staging directory made by pack_first.py. */
#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "lfs2.h"

#if LFS2_VERSION != 0x0002000b || LFS2_DISK_VERSION != 0x00020001
#error Review the target MicroPython filesystem before changing the image format
#endif

enum { SECTOR=4096, COUNT=512, CACHE=128, ALIGN=32, FILES=10 };
static uint8_t disk[SECTOR*COUNT], scratch[98304], actual[98304];
static uint8_t rd[CACHE], wr[CACHE], look[32], file_cache[CACHE];
static lfs2_t fs;
static const struct lfs2_file_config file_cfg={.buffer=file_cache};
#define CHECK(x) do{ if(!(x)){fprintf(stderr,"First-image validation failed at line %d\n",__LINE__);exit(1);} }while(0)

static uint8_t *region(lfs2_block_t b, lfs2_off_t off, lfs2_size_t n){
    CHECK(b<COUNT && off<=SECTOR && n<=SECTOR-off && off%ALIGN==0 && n%ALIGN==0);
    return disk+b*SECTOR+off;
}
static int read_block(const struct lfs2_config *c,lfs2_block_t b,lfs2_off_t off,void *out,lfs2_size_t n){
    (void)c;
    memcpy(out,region(b,off,n),n);
    return 0;
}
static int program(const struct lfs2_config *c,lfs2_block_t b,lfs2_off_t off,const void *in,lfs2_size_t n){
    (void)c;
    uint8_t *to=region(b,off,n);
    for(lfs2_size_t i=0;i<n;i++){
        uint8_t v=((const uint8_t*)in)[i];
        CHECK((to[i]&v)==v);
        to[i]=v;
    }
    return 0;
}
static int erase(const struct lfs2_config *c,lfs2_block_t b){
    (void)c;
    memset(region(b,0,SECTOR),0xff,SECTOR);
    return 0;
}
static int sync_block(const struct lfs2_config *c){(void)c;return 0;}
static const struct lfs2_config cfg={
    .read=read_block,.prog=program,.erase=erase,.sync=sync_block,
    .read_size=ALIGN,.prog_size=ALIGN,.block_size=SECTOR,.block_count=COUNT,
    .block_cycles=100,.cache_size=CACHE,.lookahead_size=sizeof look,
    .read_buffer=rd,.prog_buffer=wr,.lookahead_buffer=look
};
static void check_file(const char *name,int make){
    FILE *f=fopen(name,"rb");
    CHECK(f);
    size_t n=fread(scratch,1,sizeof scratch,f);
    CHECK(n && n<sizeof scratch && feof(f) && !ferror(f));
    CHECK(fclose(f)==0);
    lfs2_file_t fd;
    int flags=make?LFS2_O_CREAT|LFS2_O_EXCL|LFS2_O_WRONLY:LFS2_O_RDONLY;
    CHECK(lfs2_file_opencfg(&fs,&fd,name,flags,&file_cfg)==0);
    if(make){
        CHECK(lfs2_file_write(&fs,&fd,scratch,n)==(int)n);
    }else{
        CHECK(lfs2_file_size(&fs,&fd)==(int)n);
        CHECK(lfs2_file_read(&fs,&fd,actual,n)==(int)n && memcmp(scratch,actual,n)==0);
    }
    CHECK(lfs2_file_close(&fs,&fd)==0);
}
static void mount_disk(void){
    memset(&fs,0,sizeof fs);
    memset(rd,0,sizeof rd);memset(wr,0,sizeof wr);memset(look,0,sizeof look);
    CHECK(lfs2_mount(&fs,&cfg)==0);
    struct lfs2_fsinfo info;
    CHECK(lfs2_fs_stat(&fs,&info)==0 && info.block_size==SECTOR &&
          info.block_count==COUNT && info.disk_version==LFS2_DISK_VERSION);
}
int main(int argc,char **argv){
    CHECK(argc==FILES+2);
    int build=strcmp(argv[1],"build")==0;
    CHECK(build || strcmp(argv[1],"verify")==0);
    for(int i=2;i<argc;i++)CHECK(strspn(argv[i],"abcdefghijklmnopqrstuvwxyz_0123456789.")==strlen(argv[i]));
    if(build){
        memset(disk,0xff,sizeof disk);
        CHECK(lfs2_format(&fs,&cfg)==0);
        mount_disk();
        for(int i=2;i<argc;i++)check_file(argv[i],1);
        CHECK(lfs2_unmount(&fs)==0);
        FILE *f=fopen("volume.bin","wb");
        CHECK(f && fwrite(disk,1,sizeof disk,f)==sizeof disk && fclose(f)==0);
    }
    memset(disk,0,sizeof disk);
    FILE *f=fopen("volume.bin","rb");
    CHECK(f && fread(disk,1,sizeof disk,f)==sizeof disk && fgetc(f)==EOF && !ferror(f) && fclose(f)==0);
    mount_disk();
    lfs2_dir_t dir;
    struct lfs2_info ent;
    int n=0,rc;
    CHECK(lfs2_dir_open(&fs,&dir,"/")==0);
    while((rc=lfs2_dir_read(&fs,&dir,&ent))>0){
        if(!strcmp(ent.name,".") || !strcmp(ent.name,".."))continue;
        CHECK(ent.type==LFS2_TYPE_REG);
        n++;
    }
    CHECK(rc==0 && n==FILES && lfs2_dir_close(&fs,&dir)==0);
    for(int i=2;i<argc;i++)check_file(argv[i],0);
    int used=lfs2_fs_size(&fs);
    CHECK(used>0 && used<COUNT-64);
    CHECK(lfs2_unmount(&fs)==0);
    printf("LittleFS 2.1 verified %d files, %d/%d blocks used\n",n,used,COUNT);
    return 0;
}
