package pointcloud;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashSet;
import java.util.Locale;
import java.util.OptionalDouble;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.locationtech.proj4j.CRSFactory;
import org.locationtech.proj4j.CoordinateReferenceSystem;
import org.tinylog.Logger;

import broker.TimeSlice;
import pointdb.las.Las;
import pointdb.las.Laz;
import rasterunit.Tile;
import remotetask.CancelableRemoteProxy;
import remotetask.PrintLineStreamAdapter;
import util.Timer;
import util.Util;

public class Importer extends CancelableRemoteProxy {	

	public static final CRSFactory CRS_FACTORY = new CRSFactory();

	private final PointCloud pointcloud;

	private final Rect2d filterRect; // nullable
	private final AttributeSelector selector;
	private final int compression_level; // default if == Integer.MIN_VALUE
	private final boolean isDryRun;

	private static final int READ_MAX_BYTES = 1_000_000_000;

	public int file_counter = 0;
	public int file_error_counter = 0;
	public int las_file_counter = 0;
	public int laz_file_counter = 0;

	private long file_size_sum;
	private long las_file_size_sum;
	private long laz_file_size_sum;

	private long dryRunFilesPointCount = 0;
	private TreeSet<Integer> dryRunPointDataFormat = new  TreeSet<Integer>();

	public Importer(PointCloud pointcloud, Rect2d filterRect, AttributeSelector selector, int compression_level, boolean isDryRun) {
		this.pointcloud = pointcloud;
		this.filterRect = filterRect;
		this.selector = selector;
		this.compression_level = compression_level;
		this.isDryRun = isDryRun;
	}

	/**
	 * 
	 * @param root directory or file
	 * @throws IOException
	 */
	public void importDirectory(Path root, TimeSlice timeSlice) throws IOException {
		Path[] paths = null;
		if(isCanceled()) {
			throw new RuntimeException("canceled");
		}
		if(root.toFile().isFile()) {
			paths = new Path[]{root};
		} else {
			paths = Util.getPaths(root);
			for(Path path:paths) {
				if(path.toFile().isDirectory()) {
					importDirectory(path, timeSlice);
				}
			}
		}
		if(isCanceled()) {
			throw new RuntimeException("canceled");
		}
		for(Path path:paths) {
			if(isCanceled()) {
				throw new RuntimeException("canceled");
			}
			if(path.toFile().isFile()) {				
				try {
					String filename = path.getFileName().toString().toLowerCase();
					String ext = filename.substring(filename.lastIndexOf('.')+1);
					if(ext.trim().toLowerCase().equals("las") || ext.trim().toLowerCase().equals("laz")) {
						//Logger.info("import file "+path);
						setMessage("import file "+ path + " :: imported files " + file_counter + ",   erroneous files " + file_error_counter);
						if(isCanceled()) {
							throw new RuntimeException("canceled");
						}
						importFile(path, timeSlice);
					} else {
						//Logger.info("skip file "+path);	
					}
				} catch(Exception e) {
					file_error_counter++;
					e.printStackTrace();
					e.printStackTrace(new PrintLineStreamAdapter(s -> log(s)));
				}

			}
		}	}

	private void importFile(Path filename, TimeSlice timeSlice) throws IOException {
		Logger.info("import " + filename);
		Timer.start("import");

		Las las = null;
		Laz laz = null;
		boolean isLas = true;
		if(filename.toString().toLowerCase().endsWith(".las")) {
			las = new Las(filename);
			Logger.info(las);
		} else if(filename.toString().toLowerCase().endsWith(".laz")) {
			laz = new Laz(filename);
			isLas = false;
			Logger.info(laz);
		} else {
			throw new RuntimeException("unknown extension");
		}

		if(isDryRun) {
			processDryRun(isLas, las, laz);
		} else {
			processEPSG(isLas, las, laz);		
			processData(timeSlice, isLas, las, laz);
		}

		long filesize = 0;
		try {
			filesize = Files.size(filename);
		} catch(Exception e) {
			log("ERROR in get file size " + filename + "  " + e.getMessage());
		}

		file_counter++;
		file_size_sum += filesize;
		if(las != null) {
			las_file_counter++;
			las_file_size_sum += filesize;
		}
		if(laz != null) {
			laz_file_counter++;
			laz_file_size_sum += filesize;
		}
	}

	private void processDryRun(boolean isLas, Las las, Laz laz) {
		final long las_number_of_point_records = isLas ? las.number_of_point_records : laz.number_of_point_records;
		dryRunFilesPointCount += las_number_of_point_records;
		final int las_record_format = isLas ? las.point_data_record_format : laz.header.getPointDataRecordFormat();
		dryRunPointDataFormat.add(las_record_format);
	}

	private void processEPSG(boolean isLas, Las las, Laz laz) throws IOException {
		final int fileEPSG = isLas ? las.readEPSG() : laz.readEPSG();
		if(fileEPSG != 0) {
			Logger.info("fileEpsg " + fileEPSG);
			if(pointcloud.hasCode()) {
				//TODO
			} else {
				pointcloud.setCodeEPSG(fileEPSG);
				if(!pointcloud.hasProj4()) {
					try {
						String fileCode = "EPSG:"+fileEPSG;
						CoordinateReferenceSystem crs = CRS_FACTORY.createFromName(fileCode);
						if(crs != null) {
							String fileProj4 = crs.getParameterString();
							if(fileProj4 != null && !fileProj4.isEmpty()) {
								Logger.info("set proj4: " + fileProj4);
								pointcloud.setProj4(fileProj4);
							} else {
								Logger.warn("could not get proj4 of epsg");
							}
						} else {
							Logger.warn("could not get proj4 of epsg");
						}
					} catch(Exception e) {
						Logger.warn("could not get proj4 of epsg: " + e);
					}
				}
			}
		}

	}

	private void processData(TimeSlice timeSlice, boolean isLas, Las las, Laz laz) throws IOException {

		final double[] las_scale_factor = isLas ? las.scale_factor : laz.scale_factor;
		final double[] las_offset = isLas ? las.offset : laz.offset;
		final long las_number_of_point_records = isLas ? las.number_of_point_records : laz.number_of_point_records;
		final int record_count_max = READ_MAX_BYTES / (isLas ? las.point_Data_Record_Length : laz.point_Data_Record_Length);

		final double xcellsize = pointcloud.getCellsize();
		final double ycellsize = pointcloud.getCellsize();

		double xlasmin = isLas ? las.min[0] : laz.min[0];
		double ylasmin = isLas ? las.min[1] : laz.min[1];
		double xlasmax = isLas ? las.max[0] : laz.max[0];
		double ylasmax = isLas ? las.max[1] : laz.max[1];

		if(filterRect != null) {
			if(xlasmin < filterRect.xmin) {
				xlasmin = filterRect.xmin;
			}
			if(ylasmin < filterRect.ymin) {
				ylasmin = filterRect.ymin;
			}
			if(xlasmax > filterRect.xmax) {
				xlasmax = filterRect.xmax;
			}
			if(ylasmax > filterRect.ymax) {
				ylasmax = filterRect.ymax;
			}
		}

		final P2d celloffset = pointcloud.getOrSetCelloffset(Math.floor(xlasmin / xcellsize), Math.floor(ylasmin / ycellsize));
		final double xcelloffset = celloffset.x;
		final double ycelloffset = celloffset.y;

		final double xcellscale = pointcloud.getCellscale();
		final double ycellscale = pointcloud.getCellscale();
		final double zcellscale = pointcloud.getCellscale();

		final int xlascellmin = (int) (Math.floor(xlasmin / xcellsize) - xcelloffset);
		final int xlascellmax = (int) (Math.floor(xlasmax / xcellsize) - xcelloffset);
		final int ylascellmin = (int) (Math.floor(ylasmin / ycellsize) - ycelloffset);
		final int ylascellmax = (int) (Math.floor(ylasmax / ycellsize) - ycelloffset);

		final double xscale = las_scale_factor[0];
		final double yscale = las_scale_factor[1];
		final double zscale = las_scale_factor[2];
		final double xoff = las_offset[0];
		final double yoff = las_offset[1];
		final double zoff = las_offset[2];

		long pos = 0;
		int subdividedLen = 0;  // 0 == no subdivision
		while(pos < las_number_of_point_records) {
			final long current_long_len = subdividedLen > 0 ? subdividedLen : las_number_of_point_records - pos;
			final int len = current_long_len >= record_count_max ? record_count_max : (int) current_long_len;
			Timer.resume("get records");
			final CellTable recordTable = isLas ? las.getRecords(pos, len) : laz.getRecords(pos, len);
			//Logger.info(Timer.stop("get records"));

			Timer.resume("convert records");

			final int[] xs = recordTable.x;
			final int[] ys = recordTable.y;
			final int[] zs = recordTable.z;
			final char[] intensity = recordTable.intensity;
			final byte[] returnNumber = recordTable.returnNumber;
			final byte[] returns = recordTable.returns;
			final BitSet scanDirectionFlag = recordTable.scanDirectionFlag;
			final BitSet edgeOfFlightLine = recordTable.edgeOfFlightLine;
			final byte[] classification = recordTable.classification;
			final byte[] scanAngleRank = recordTable.scanAngleRank;
			final long[] gpsTime = recordTable.gpsTime;
			final char[] red = recordTable.red;
			final char[] green = recordTable.green;
			final char[] blue = recordTable.blue;

			final int[] xrange = Util.getRange(xs);
			final int[] yrange = Util.getRange(ys);

			Logger.info("xyrange "+Arrays.toString(xrange) + " " + Arrays.toString(yrange));

			final double xmin = (xrange[0] * xscale) + xoff;
			final double xmax = (xrange[1] * xscale) + xoff;
			final double ymin = (yrange[0] * yscale) + yoff;
			final double ymax = (yrange[1] * yscale) + yoff;

			Logger.info(xmin+" "+ymin+" "+xmax+" "+ymax+"     "+(xmax-xmin)+" "+(ymax-ymin));


			int xcellmin = (int) (Math.floor(xmin / xcellsize) - xcelloffset);
			int xcellmax = (int) (Math.floor(xmax / xcellsize) - xcelloffset);
			int ycellmin = (int) (Math.floor(ymin / ycellsize) - ycelloffset);
			int ycellmax = (int) (Math.floor(ymax / ycellsize) - ycelloffset);

			if(xcellmin < xlascellmin) {
				xcellmin = xlascellmin;
			}
			if(xcellmin > xlascellmax) {
				xcellmin = xlascellmax;
			}
			if(ycellmin < ylascellmin) {
				ycellmin = ylascellmin;
			}
			if(ycellmin > ylascellmax) {
				ycellmin = ylascellmax;
			}
			if(xcellmax > xlascellmax) {
				xcellmax = xlascellmax;
			}
			if(xcellmax < xlascellmin) {
				xcellmax = xlascellmin;
			}
			if(ycellmax > ylascellmax) {
				ycellmax = ylascellmax;
			}
			if(ycellmax < ylascellmin) {
				ycellmax = ylascellmin;
			}


			final int xcellrange = xcellmax - xcellmin + 1;
			final int ycellrange = ycellmax - ycellmin + 1;
			final long totalCellCount = ((long) xcellrange) * ((long) ycellrange);
			Logger.info("cell "+xcellmin+" "+ycellmin+" "+xcellmax+" "+ycellmax+"     "+xcellrange+" "+ycellrange + "   " + totalCellCount);
			final int maxCellCountPerBatch = 1024*1024;
			if(totalCellCount > maxCellCountPerBatch) {
				subdividedLen = len / 2;
				if(subdividedLen < 1) {
					subdividedLen = 1;
				}
				continue; // process smaller set of point records	
			}
			subdividedLen = 0; // no subdivision
			pos += len; // process len point records

			//Timer.start("cell count");
			final int[][] cellcnt = new int[ycellrange][xcellrange]; // upper bound of point count of cell
			for (int i = 0; i < len; i++) {
				final double x = (xs[i] * xscale) + xoff;
				final double y = (ys[i] * yscale) + yoff;
				final int xcell = (int)(Math.floor(x / xcellsize) - xcelloffset) - xcellmin;
				final int ycell = (int)(Math.floor(y / ycellsize) - ycelloffset) - ycellmin;
				if(0 <= xcell && xcell < xcellrange && 0 <= ycell && ycell < ycellrange) {
					cellcnt[ycell][xcell]++;
				}
			}
			//Logger.info(Timer.stop("cell count"));

			final boolean useIntensity = intensity != null && selector.intensity;
			final boolean useReturnNumber = returnNumber != null && selector.returnNumber;
			final boolean useReturns = returns != null && selector.returns;
			final boolean useScanDirectionFlag = scanDirectionFlag != null && selector.scanDirectionFlag;
			final boolean useEdgeOfFlightLine = edgeOfFlightLine != null && selector.edgeOfFlightLine;
			final boolean useClassification = classification != null && selector.classification;
			final boolean useScanAngleRank = scanAngleRank != null && selector.scanAngleRank;
			final boolean useGpsTime = gpsTime != null && selector.gpsTime;
			final boolean useRed = red != null && selector.red;
			final boolean useGreen = green != null && selector.green;
			final boolean useBlue = blue != null && selector.blue;

			//Timer.start("cell init");
			final CellTable[][] cells = new CellTable[ycellrange][xcellrange];
			//int cellTotalCount = 0;
			final int cz = 0;
			for (int cy = 0; cy < ycellrange; cy++) {
				for (int cx = 0; cx < xcellrange; cx++) {
					final int cnt = cellcnt[cy][cx];
					if(cnt > 0) {
						//Logger.info(x+" "+y+"  cnt "+cnt);
						//cellcnt[y][x] = 0;
						final CellTable cell = new CellTable(cx, cy, cz, 0, new int[cnt], new int[cnt], new int[cnt]);
						if(useIntensity) {
							cell.intensity = new char[cnt];
						}
						if(useReturnNumber) {
							cell.returnNumber = new byte[cnt];
						}
						if(useReturns) {
							cell.returns = new byte[cnt];
						}
						if(useScanDirectionFlag) {
							cell.scanDirectionFlag = new BitSet(cnt);
						}
						if(useEdgeOfFlightLine) {
							cell.edgeOfFlightLine = new BitSet(cnt);
						}
						if(useClassification) {
							cell.classification = new byte[cnt];
						}
						if(useScanAngleRank) {
							cell.scanAngleRank = new byte[cnt];
						}
						if(useGpsTime) {
							cell.gpsTime = new long[cnt];
						}
						if(useRed) {
							cell.red = new char[cnt];
						}
						if(useGreen) {
							cell.green = new char[cnt];
						}
						if(useBlue) {
							cell.blue = new char[cnt];
						}
						cells[cy][cx] = cell;
						//cellTotalCount++;
					}
				}
			}
			//Logger.info(Timer.stop("cell init")+"  "+cellTotalCount+" cells of "+(ycellrange * xcellrange));

			for (int i = 0; i < len; i++) {
				final double x = (xs[i] * xscale) + xoff;
				final double y = (ys[i] * yscale) + yoff;
				if(xlasmin <= x && x <= xlasmax && ylasmin <= y && y <= ylasmax) { // extent check of las file
					final int xcell = (int)(Math.floor(x / xcellsize) - xcelloffset) - xcellmin;
					final int ycell = (int)(Math.floor(y / ycellsize) - ycelloffset) - ycellmin;
					//if(0 <= xcell && xcell < xcellrange && 0 <= ycell && ycell < ycellrange) { // extent check of cells
					//int xloc = (int) Math.round((x % xcellsize) * xcellscale); // not correct for x values below zero
					//int yloc = (int) Math.round((y % ycellsize) * ycellscale); // not correct for y values below zero
					//int xloc = (int) Math.round(floorMod(x, xcellsize) * xcellscale); // floor for x values below zero, not correct, may round over cell bound
					//int yloc = (int) Math.round(floorMod(y, ycellsize) * ycellscale); // floor for y values below zero, not correct, may round over cell bound
					final int xloc = (int) (floorMod(x, xcellsize) * xcellscale); // floor for x values below zero, then positive local floor
					final int yloc = (int) (floorMod(y, ycellsize) * ycellscale); // floor for y values below zero, then positive local floor
					//Logger.info(xs[i]+" "+x+" "+xcell+"    "+xloc);
					//Logger.info(ys[i]+" "+y+" "+ycell+"    "+yloc);		
					//int cnt = cellcnt[ycell][xcell]++;
					final CellTable cellTable = cells[ycell][xcell];
					final int cnt = cellTable.rows++;
					cellTable.x[cnt] = xloc;
					cellTable.y[cnt] = yloc;
					final double z = (zs[i] * zscale) + zoff;
					final int zloc = (int) Math.round(z * zcellscale);
					cellTable.z[cnt] = zloc;
					if(useIntensity) {
						cellTable.intensity[cnt] = intensity[i];
					}
					if(useReturnNumber) {
						cellTable.returnNumber[cnt] = returnNumber[i];
						//Logger.info("set returnNumber " + returnNumber[i]);
					} 
					if(useReturns) {
						cellTable.returns[cnt] = returns[i];
					}
					if(useScanDirectionFlag && scanDirectionFlag.get(i)) {
						cellTable.scanDirectionFlag.set(cnt);
					}
					if(useEdgeOfFlightLine && edgeOfFlightLine.get(i)) {
						cellTable.edgeOfFlightLine.set(cnt);
					}
					if(useClassification) {
						cellTable.classification[cnt] = classification[i];
					}
					if(useScanAngleRank) {
						cellTable.scanAngleRank[cnt] = scanAngleRank[i];
					}
					if(useGpsTime) {
						cellTable.gpsTime[cnt] = gpsTime[i];
						/*long gps = gpsTime[i];
						if(i<10) {
							Logger.info(gps+"   "+refDateTime.plusNanos(gps));
						}*/
					}
					if(useRed) {
						cellTable.red[cnt] = red[i];
					}
					if(useGreen) {
						cellTable.green[cnt] = green[i];
					}
					if(useBlue) {
						cellTable.blue[cnt] = blue[i];
					}
					//}
				}
			}
			//Logger.info(Timer.stop("convert records"));

			writeCells(cells, xcellmin, ycellmin, xcellrange, ycellrange, timeSlice);
		}
		//Logger.info("done");
		Logger.info(Timer.stop("import"));	
		//Logger.info(Timer.toStringAll());
	}

	private void writeCells(CellTable[][] cells, int xcellmin, int ycellmin, int xcellrange, int ycellrange, TimeSlice timeSlice) throws IOException {
		for (int y = 0; y < ycellrange; y++) {
			for (int x = 0; x < xcellrange; x++) {
				CellTable cellTable = cells[y][x];
				if(cellTable != null) {
					cellTable.cleanup();
					final int tx = x + xcellmin;
					final int ty = y + ycellmin;
					final int tz = 0;
					//Timer.resume("get old CellTable");
					final CellTable oldCellTable = pointcloud.getCellTable(tx, ty, tz, timeSlice.id);
					//Logger.info(Timer.stop("get old CellTable"));
					if(oldCellTable != null) {
						//Timer.resume("merge CellTable");
						cellTable = CellTable.merge(oldCellTable, cellTable);
						/*if(cellTable.returnNumber != null && cellTable.returnNumber.length > 0) {
							Logger.info("cellTable.returnNumber " + cellTable.returnNumber[0]);								
						}*/
						//Logger.info(Timer.stop("merge CellTable"));
					}
					//Timer.resume("create tile");
					final Tile tile = pointcloud.createTile(cellTable, tx, ty, tz, timeSlice.id, compression_level);

					/*pointcloud.getGriddb();
					CellTable newCellTable = pointcloud.getCellTable(GridDB.tileToCell(tile), new AttributeSelector(true));
					if(newCellTable.returnNumber != null && newCellTable.returnNumber.length > 0) {
						Logger.info("newCellTable.returnNumber " + newCellTable.returnNumber[0]);								
					}
					PointTable newPointTable = pointcloud.cellTableToPointTable(newCellTable);
					if(newPointTable.returnNumber != null && newPointTable.returnNumber.length > 0) {
						Logger.info("newPointTable.returnNumber " + newPointTable.returnNumber[0]);								
					}*/

					//Logger.info(Timer.stop("create tile"));
					//Logger.info(tile);
					//Timer.resume("write tile");
					pointcloud.writeTile(tile);
					//Logger.info(Timer.stop("write tile"));


					/*double px = (pointcloud.getCelloffset().x + x) * pointcloud.getCellsize();
					double py = (pointcloud.getCelloffset().y + y) * pointcloud.getCellsize();
					Logger.info("tps" + px + "   " + py);
					Stream<PointTable> tps = pointcloud.getPointTables(px, py, px + 100, py + 100, new AttributeSelector(true));
					tps.forEach(pt -> {
						Logger.info("pt");
						if(pt.returnNumber != null && pt.returnNumber.length > 0) {
							Logger.info("pt.returnNumber " + pt.returnNumber[0]);								
						}
					});*/
				}
			}
		}
		pointcloud.commit();
	}

	public static double floorMod(double x, double y) {
		return x - Math.floor(x / y) * y;
	}

	@Override
	public void process() throws Exception {
		throw new RuntimeException("'process' should not be called for this class.");		
	}

	public void printStats() {
		log("  ******************************************************************  ");
		if(isDryRun) {
			log("Point count: " + String.format("%,d", dryRunFilesPointCount));
			log("Point record format: " + dryRunPointDataFormat.toString());
		}

		if(las_file_counter != 0) {
			log("LAS files: " + las_file_counter);
		}
		if(laz_file_counter != 0) {
			log("LAZ files: " + laz_file_counter);
		}

		if(las_file_counter != 0) {
			log("LAS files size: " + formatByteSize(las_file_size_sum));
		}
		if(laz_file_counter != 0) {
			log("LAZ files size: " + formatByteSize(laz_file_size_sum));
		}

		if((las_file_counter != 0 && laz_file_counter != 0) || (las_file_counter == 0 && laz_file_counter == 0)) {
			log("Total files: " + file_counter);
		}
		log("Error files: " + file_error_counter);

		long rsdbFree = Paths.get(".").toFile().getUsableSpace();

		log("Available disk space at RSDB location: " + formatByteSize(rsdbFree));



		if(isDryRun) {
			double pointBytesMax = 
					4d /*xs*/
					+ 4d /*ys*/
					+ 4d /*zs*/
					+ 2d /*intensity*/
					+ 1d /*returnNumber*/
					+ 1d /*returns*/
					+ (1d/8d) /*scanDirectionFlag*/
					+ (1d/8d) /*edgeOfFlightLine*/
					+ 1d /*classification*/
					+ 1d /*scanAngleRank*/
					+ 8d /*gpsTime*/
					+ 2d /*red*/
					+ 2d /*green*/
					+ 2d /*blue*/
					;

			long layerSizeMax = (long) (dryRunFilesPointCount * pointBytesMax);
			OptionalDouble max = dryRunPointDataFormat.stream().mapToDouble(f->pointBytesRaw(f)).max();
			if(max.isPresent()) {
				layerSizeMax = (long) (dryRunFilesPointCount * max.getAsDouble());
			}
			//long layerSizeEst = dryRunFilesPointCount * 7;
			long layerSizeEst = (long) (layerSizeMax * 0.4d);
			log("Estimated pointcloud layer size: " + formatByteSize(layerSizeEst));
			log("Maximum pointcloud layer size: " + formatByteSize(layerSizeMax) + " (probably a big overestimate)");

			if(layerSizeMax <= rsdbFree) {
				log("Disk space seems to be sufficient.");
			} else if(layerSizeEst <= rsdbFree) {
				log("Disk space may be sufficient.");
			} else {
				log("Disk space is probably insufficient.");
			}
		} else {
			try {			
				long layerSize = folderSize(pointcloud.config.path);
				log("Pointcloud layer size: " + formatByteSize(layerSize));
			} catch (Exception e) {
				log("folder size error: " + e.getMessage());
			}
		}		
		log("  ******************************************************************  ");
	}

	private static double pointBytesRaw(int pointRecordFormat) {
		switch(pointRecordFormat) {
		case 0:
			return 4d /*xs*/
					+ 4d /*ys*/
					+ 4d /*zs*/
					+ 2d /*intensity*/
					+ 1d /*returnNumber*/
					+ 1d /*returns*/
					+ (1d/8d) /*scanDirectionFlag*/
					+ (1d/8d) /*edgeOfFlightLine*/
					+ 1d /*classification*/
					+ 1d /*classificationFlags*/
					+ 1d /*scanAngleRank*/
					/*+ 1d*/ /*userData*/
					/*+ 2d*/ /*pointSourceId*/
					/*+ 8d*/ /*gpsTime*/
					/*+ 2d*/ /*red*/
					/*+ 2d*/ /*green*/
					/*+ 2d*/ /*blue*/
					/*+ 2d*/ /*nir*/
					/*+ 29d*/ /*waveform*/
					;
		case 1:
			return 4d /*xs*/
					+ 4d /*ys*/
					+ 4d /*zs*/
					+ 2d /*intensity*/
					+ 1d /*returnNumber*/
					+ 1d /*returns*/
					+ (1d/8d) /*scanDirectionFlag*/
					+ (1d/8d) /*edgeOfFlightLine*/
					+ 1d /*classification*/
					+ 1d /*classificationFlags*/
					+ 1d /*scanAngleRank*/
					/*+ 1d*/ /*userData*/
					/*+ 2d*/ /*pointSourceId*/
					/*+ 8d*/ /*gpsTime*/
					/*+ 2d*/ /*red*/
					/*+ 2d*/ /*green*/
					/*+ 2d*/ /*blue*/
					/*+ 2d*/ /*nir*/
					/*+ 29d*/ /*waveform*/
					;
		case 2:
			return 4d /*xs*/
					+ 4d /*ys*/
					+ 4d /*zs*/
					+ 2d /*intensity*/
					+ 1d /*returnNumber*/
					+ 1d /*returns*/
					+ (1d/8d) /*scanDirectionFlag*/
					+ (1d/8d) /*edgeOfFlightLine*/
					+ 1d /*classification*/
					+ 1d /*classificationFlags*/
					+ 1d /*scanAngleRank*/
					/*+ 1d*/ /*userData*/
					/*+ 2d*/ /*pointSourceId*/
					/*+ 8d*/ /*gpsTime*/
					+ 2d /*red*/
					+ 2d /*green*/
					+ 2d /*blue*/
					/*+ 2d*/ /*nir*/
					/*+ 29d*/ /*waveform*/
					;
		case 3:
			return 4d /*xs*/
					+ 4d /*ys*/
					+ 4d /*zs*/
					+ 2d /*intensity*/
					+ 1d /*returnNumber*/
					+ 1d /*returns*/
					+ (1d/8d) /*scanDirectionFlag*/
					+ (1d/8d) /*edgeOfFlightLine*/
					+ 1d /*classification*/
					+ 1d /*classificationFlags*/
					+ 1d /*scanAngleRank*/
					/*+ 1d*/ /*userData*/
					/*+ 2d*/ /*pointSourceId*/
					/*+ 8d*/ /*gpsTime*/
					+ 2d /*red*/
					+ 2d /*green*/
					+ 2d /*blue*/
					/*+ 2d*/ /*nir*/
					/*+ 29d*/ /*waveform*/
					;
		case 4:
			return 4d /*xs*/
					+ 4d /*ys*/
					+ 4d /*zs*/
					+ 2d /*intensity*/
					+ 1d /*returnNumber*/
					+ 1d /*returns*/
					+ (1d/8d) /*scanDirectionFlag*/
					+ (1d/8d) /*edgeOfFlightLine*/
					+ 1d /*classification*/
					+ 1d /*classificationFlags*/
					+ 1d /*scanAngleRank*/
					/*+ 1d*/ /*userData*/
					/*+ 2d*/ /*pointSourceId*/
					/*+ 8d*/ /*gpsTime*/
					/*+ 2d*/ /*red*/
					/*+ 2d*/ /*green*/
					/*+ 2d*/ /*blue*/
					/*+ 2d*/ /*nir*/
					/*+ 29d*/ /*waveform*/
					;
		case 5:
			return 4d /*xs*/
					+ 4d /*ys*/
					+ 4d /*zs*/
					+ 2d /*intensity*/
					+ 1d /*returnNumber*/
					+ 1d /*returns*/
					+ (1d/8d) /*scanDirectionFlag*/
					+ (1d/8d) /*edgeOfFlightLine*/
					+ 1d /*classification*/
					+ 1d /*classificationFlags*/
					+ 1d /*scanAngleRank*/
					/*+ 1d*/ /*userData*/
					/*+ 2d*/ /*pointSourceId*/
					/*+ 8d*/ /*gpsTime*/
					+ 2d /*red*/
					+ 2d /*green*/
					+ 2d /*blue*/
					/*+ 2d*/ /*nir*/
					/*+ 29d*/ /*waveform*/
					;
		case 6:
			return 4d /*xs*/
					+ 4d /*ys*/
					+ 4d /*zs*/
					+ 2d /*intensity*/
					+ 1d /*returnNumber*/
					+ 1d /*returns*/
					+ 1d /*classificationFlags*/
					+ 1d /*classification*/
					/*+ 1d*/ /*userData*/
					+ 1d /*scanAngle*/
					/*+ 2d*/ /*pointSourceId*/
					/*+ 8d*/ /*gpsTime*/
					/*+ 2d*/ /*red*/
					/*+ 2d*/ /*green*/
					/*+ 2d*/ /*blue*/
					/*+ 2d*/ /*nir*/
					/*+ 29d*/ /*waveform*/
					;
		case 7:
			return 4d /*xs*/
					+ 4d /*ys*/
					+ 4d /*zs*/
					+ 2d /*intensity*/
					+ 1d /*returnNumber*/
					+ 1d /*returns*/
					+ 1d /*classificationFlags*/
					+ 1d /*classification*/
					/*+ 1d*/ /*userData*/
					+ 1d /*scanAngle*/
					/*+ 2d*/ /*pointSourceId*/
					/*+ 8d*/ /*gpsTime*/
					+ 2d /*red*/
					+ 2d /*green*/
					+ 2d /*blue*/
					/*+ 2d*/ /*nir*/
					/*+ 29d*/ /*waveform*/
					;
		case 8:
			return 4d /*xs*/
					+ 4d /*ys*/
					+ 4d /*zs*/
					+ 2d /*intensity*/
					+ 1d /*returnNumber*/
					+ 1d /*returns*/
					+ 1d /*classificationFlags*/
					+ 1d /*classification*/
					/*+ 1d*/ /*userData*/
					+ 1d /*scanAngle*/
					/*+ 2d*/ /*pointSourceId*/
					/*+ 8d*/ /*gpsTime*/
					+ 2d /*red*/
					+ 2d /*green*/
					+ 2d /*blue*/
					/*+ 2d*/ /*nir*/
					/*+ 29d*/ /*waveform*/
					;
		case 9:
			return 4d /*xs*/
					+ 4d /*ys*/
					+ 4d /*zs*/
					+ 2d /*intensity*/
					+ 1d /*returnNumber*/
					+ 1d /*returns*/
					+ 1d /*classificationFlags*/
					+ 1d /*classification*/
					/*+ 1d*/ /*userData*/
					+ 2d /*scanAngle*/
					/*+ 2d*/ /*pointSourceId*/
					/*+ 8d*/ /*gpsTime*/
					/*+ 2d*/ /*red*/
					/*+ 2d*/ /*green*/
					/*+ 2d*/ /*blue*/
					/*+ 2d*/ /*nir*/
					/*+ 29d*/ /*waveform*/
					;
		case 10:
			return 4d /*xs*/
					+ 4d /*ys*/
					+ 4d /*zs*/
					+ 2d /*intensity*/
					+ 1d /*returnNumber*/
					+ 1d /*returns*/
					+ 1d /*classificationFlags*/
					+ 1d /*classification*/
					/*+ 1d*/ /*userData*/
					+ 2d /*scanAngle*/
					/*+ 2d*/ /*pointSourceId*/
					/*+ 8d*/ /*gpsTime*/
					+ 2d /*red*/
					+ 2d /*green*/
					+ 2d /*blue*/
					/*+ 2d*/ /*nir*/
					/*+ 29d*/ /*waveform*/
					;
		default:
			throw new IllegalArgumentException("Unknown point record format: " + pointRecordFormat);
		}
	}

	public static String formatByteSize(long bytes) {
		int base = 1024;
		String[] units = {"B", "KB", "MB", "GB", "TB", "PB", "EB"};
		int decimals = 0;

		if (bytes < 0) {
			throw new IllegalArgumentException("bytes must be >= 0, but was " + bytes);
		}
		if (bytes < base) {
			return bytes + " " + units[0];
		}

		int exp = 0;
		double value = bytes;
		while (value >= base && exp < units.length - 1) {
			value /= base;
			exp++;
		}

		if (Math.round(value * Math.pow(10, decimals)) / Math.pow(10, decimals) >= base
				&& exp < units.length - 1) {
			value /= base;
			exp++;
		}

		return String.format("%." + decimals + "f %s", value, units[exp]);
	}

	public static long folderSize(Path folder) {
		try (Stream<Path> walk = Files.walk(folder)) {
			return walk.filter(Files::isRegularFile)
					.mapToLong(p -> {
						try { 
							return Files.size(p); 
						}
						catch (IOException e) {
							throw new UncheckedIOException(e);
						}
					})
					.sum();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

}
