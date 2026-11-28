package hfutinvincible.tool.criterion;

import org.jblas.DoubleMatrix;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ColumnIndexedDoubleMatrixTest {
    @Test
    void appendsAndReplacesIndependentColumnsWithoutChangingEarlierValues() {
        ColumnIndexedDoubleMatrix matrix = new ColumnIndexedDoubleMatrix(2);
        DoubleMatrix source = new DoubleMatrix(2, 1, 2.0, 3.0);
        matrix.addColumn("one", source).addColumn("two", new DoubleMatrix(2, 1, 4.0, 5.0));
        source.put(0, 10);
        matrix.getColumn("one").put(1, 10);
        matrix.setColumn("two", values -> values.muli(2));

        assertEquals(2, matrix.getColumnNum());
        assertEquals("one", matrix.getColumnName(0));
        assertEquals(0, matrix.getColumnIndex("one"));
        assertEquals(2, matrix.get(0, 0));
        assertEquals(3, matrix.get(1, "one"));
        assertEquals(8, matrix.get(0, "two"));
        assertEquals(10, matrix.get(1, 1));
    }
}
