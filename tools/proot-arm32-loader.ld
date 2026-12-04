/* Fixed-address ARM32 PRoot trampoline.
 *
 * Keep the ELF header, program-header table and executable instructions in
 * one PT_LOAD. Some Android 9 vendor kernels map split PT_LOAD segments at
 * different addresses for this packaged loader, leaving e_entry unmapped.
 * The image begins at 0x1fffc000; _start is deliberately placed at
 * 0x20000000, matching LOADER_ADDRESS in PRoot's ARM arch.h.
 */
ENTRY(_start)

PHDRS
{
  loader PT_LOAD FILEHDR PHDRS FLAGS(5);
  exidx 0x70000001;
  stack PT_GNU_STACK FLAGS(6);
}

SECTIONS
{
  . = 0x20000000;

  .text :
  {
    *(.text .text.* .gnu.linkonce.t.*)
  } :loader

  .rodata :
  {
    *(.rodata .rodata.* .gnu.linkonce.r.*)
  } :loader

  .ARM.extab :
  {
    *(.ARM.extab* .gnu.linkonce.armextab.*)
  } :loader

  .ARM.exidx :
  {
    *(.ARM.exidx* .gnu.linkonce.armexidx.*)
  } :loader :exidx

  .data :
  {
    *(.data .data.* .gnu.linkonce.d.*)
    *(.got .got.*)
    *(.init_array .init_array.*)
    *(.fini_array .fini_array.*)
    *(.preinit_array .preinit_array.*)
  } :loader

  .bss :
  {
    *(.bss .bss.*)
    *(COMMON)
  } :loader

  /DISCARD/ :
  {
    *(.comment*)
    *(.note*)
    *(.eh_frame*)
  }
}
